// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.app.Dialog;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import org.legado.plus.Books.Book;
import org.legado.plus.OnlineExport.Result;
import static org.legado.plus.Page.*;

/** Both the shelf and reader can own a picker. Retain the job across rotation,
 * never the old Activity, dialog, or a persistent document grant. */
@SuppressWarnings("deprecation")
public final class ExportPanel extends Fragment {
    private enum Step { FORMAT, BUILD, READY, PICK, COPY, SEND, RECEIPT, SAVED, STOPPED }
    private static final String TAG="offline-export";
    private static final int CREATE=1;
    private final Handler main=new Handler(Looper.getMainLooper());
    private Context app;
    private String account,notice="";
    private Book book;
    private boolean epub=true;
    // A note selection stays in memory only, never in saved state or a temporary file.
    private record Selection(List<ReaderNotes.Item> rows,boolean markdown,String kind) {}
    private Selection selection;
    private BoxNotes.Export deviceNotes;
    private BoxClient destination;
    private BoxBookTransfer.Key pending;
    private boolean notes;
    private Step step=Step.FORMAT;
    private long pickerStarted;
    private Result preview;
    private Thread builder;
    private volatile boolean closed,revoked;
    private Dialog dialog;
    private TextView counter;
    private ProgressBar progress;
    private int percent;
    private String count="";
    private final SharedPreferences.OnSharedPreferenceChangeListener watch=(prefs,key)->{
        if(!account.equals(DavAccount.get(app).id)) invalidate();
    };

    static void open(Page page,Book book) {
        if(book.online!=null) launch(page,book,null);
    }

    static boolean notes(BookActivity page,Book book,List<ReaderNotes.Item> rows,boolean markdown,String kind) {
        return !rows.isEmpty() && launch(page,book,new Selection(new ArrayList<>(rows),markdown,kind));
    }

    private static boolean launch(Page page,Book book,Selection selection) {
        return launch(page,book,selection,null,null);
    }

    static boolean deviceNotes(BoxReadingActivity page,BoxNotes.Export snapshot) {
        return launch(page,null,null,snapshot,null);
    }

    static void sendToKindle(BoxReadingActivity page,Book book,String id) {
        if(book.online!=null) launch(page,book,null,null,id);
    }

    private static boolean launch(Page page,Book book,Selection selection,BoxNotes.Export snapshot,String target) {
        FragmentManager fm=page.getFragmentManager();
        if(page.isFinishing() || page.isDestroyed() || fm.isStateSaved() ||
                fm.findFragmentByTag(TAG)!=null) return false;
        ExportPanel panel=new ExportPanel();
        panel.selection=selection;
        panel.deviceNotes=snapshot;
        Bundle args=new Bundle();
        if(target!=null) args.putString("target",target);
        args.putBoolean("notes",selection!=null || snapshot!=null);
        if(snapshot!=null) args.putBoolean("deviceNotes",true);
        else {
            args.putString("id",book.id);
            if(book.online!=null) args.putString("catalog",book.online.catalog);
            args.putString("owner",DavAccount.get(page).id);
        }
        panel.setArguments(args);
        fm.beginTransaction().add(panel,TAG).commit();
        return true;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRetainInstance(true);
        app=getActivity().getApplicationContext();
        notes=getArguments().getBoolean("notes");
        if(notes) step=selection==null && deviceNotes==null?Step.STOPPED:Step.READY;
        if(state!=null) {
            // A recreated process has no trusted result. A pending SAF reply
            // must still be handled so its new, empty document can be removed.
            epub=state.getBoolean("epub");
            pickerStarted=state.getLong("picker");
            if(pickerStarted>0) step=Step.PICK;
            notice="导出已中断，请重新导出";
        }
        // Device exports are already in memory and independent of the phone's shelf and DAV account.
        if(getArguments().getBoolean("deviceNotes")) return;
        if(getArguments().containsKey("target")) {
            // Never resume a transfer implicitly, or redirect it to the last selected Kindle.
            destination=BoxClient.saved(app,getArguments().getString("target"));
            if(destination==null || state!=null) {
                step=Step.STOPPED;
                notice=destination==null?"请重新连接 Kindle":"传书已中断，请先核对 Kindle 书架";
                return;
            }
        }
        account=getArguments().getString("owner");
        book=new Books(app).local(getArguments().getString("id"));
        DavAccount.prefs(app).registerOnSharedPreferenceChangeListener(watch);
        if(!account.equals(DavAccount.get(app).id) || book==null ||
                (book.online==null?!notes || getArguments().containsKey("catalog"):
                !book.online.catalog.equals(getArguments().getString("catalog")))) invalidate();
    }
    @Override public void onSaveInstanceState(Bundle state) {
        state.putBoolean("epub",epub);
        if(step==Step.PICK) state.putLong("picker",pickerStarted);
        super.onSaveInstanceState(state);
    }
    @Override public void onResume() { super.onResume(); render(); }
    @Override public void onPause() { detachViews(); super.onPause(); }
    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        // The device screen handles rotation itself. Reflow without restarting the job.
        if(destination!=null) render();
    }
    @Override public void onDestroy() { dispose(); super.onDestroy(); }

    private void detachViews() {
        if(dialog!=null) dialog.dismiss();
        dialog=null;
        progress=null;
        counter=null;
    }
    private void discard() {
        if(preview!=null) preview.file().delete();
        preview=null;
    }
    private void invalidate() {
        if(revoked || closed) return;
        revoked=true;
        if(destination!=null) destination.cancel();
        if(builder!=null) builder.interrupt();
        discard();
        if(step!=Step.PICK && step!=Step.COPY) failure("");
    }
    private void dispose() {
        if(closed) return;
        closed=true;
        if(destination!=null) destination.cancel();
        if(account!=null) DavAccount.prefs(app).unregisterOnSharedPreferenceChangeListener(watch);
        detachViews();
        if(builder!=null) builder.interrupt();
        // Once copying begins, only the writer owns the file and SAF cleanup.
        discard();
    }
    private void close() {
        if(closed) return;
        dispose();
        FragmentManager fm=getFragmentManager();
        if(fm!=null && !fm.isDestroyed()) fm.beginTransaction().remove(this).commitAllowingStateLoss();
        if(notes && getActivity() instanceof BookActivity page) page.notesExported(!revoked);
    }
    private void failure(String message) {
        discard();
        step=revoked || notes?Step.STOPPED:Step.FORMAT;
        notice=revoked?"账号或书架已变动，请重新打开":message;
        render();
    }

    private void render() {
        if(closed || !isResumed() || step==Step.PICK) return;
        Page p=(Page)getActivity();
        if(p==null || p.isFinishing() || p.isDestroyed()) return;
        if(notes && step==Step.READY) { pick();return; }
        if(notes && (step==Step.STOPPED || step==Step.SAVED)) {
            if(step==Step.SAVED) {
                int total=deviceNotes!=null?deviceNotes.rows().size():selection.rows.size();
                p.message("已导出 "+total+" 条阅读记录");
            } else p.message(notice);
            close();
            return;
        }
        detachViews();
        dialog=new Dialog(p,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnCancelListener(d->close());
        ScrollView scroll=new ScrollView(p);
        int width=p.getResources().getDisplayMetrics().widthPixels;
        boolean wide=(step==Step.READY || step==Step.FORMAT) && width>=p.dp(510)
                && width>p.getResources().getDisplayMetrics().heightPixels;
        LinearLayout shell=p.column(),body=shell,actions=shell;
        int pad=p.dp(wide?16:20);
        shell.setPadding(pad,pad,pad,pad);
        scroll.addView(shell,FULL,AUTO);
        dialog.setContentView(scroll);
        String title=getArguments().containsKey("target")?"传书到 Kindle":
                notes?"导出笔记":step==Step.SAVED?"已保存":"导出书籍";
        TextView heading=p.label(title,20,INK,true);
        if(wide) {
            LinearLayout head=p.row(),columns=p.row();
            head.addView(heading);
            p.gap(head,14);
            p.add(head,p.line(book.title,16,SUB,false),0,AUTO,1);
            shell.addView(head,FULL,AUTO);
            p.gap(shell,12);
            body=p.column();
            actions=p.column();
            p.add(columns,body,0,AUTO,1);
            p.gap(columns,16);
            columns.addView(actions,p.dp(158),AUTO);
            shell.addView(columns,FULL,AUTO);
        } else {
            shell.addView(heading);
            if(step!=Step.STOPPED && book!=null) {
                p.gap(shell,8);
                shell.addView(p.line(book.title,16,SUB,false));
            }
            p.gap(shell,18);
        }
        if(destination!=null && step!=Step.STOPPED) {
            if(wide) {
                actions.addView(p.label("接收设备",13,SUB,false));
                p.gap(actions,3);
                actions.addView(p.line(destination.name,16,INK,true));
            } else actions.addView(p.line("接收设备  ·  "+destination.name,15,SUB,false));
            p.gap(actions,12);
        }
        if(step==Step.BUILD || step==Step.COPY || step==Step.SEND) {
            counter=p.label(count,15,GREEN,true);
            body.addView(counter);
            progress=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
            progress.setProgressTintList(ColorStateList.valueOf(GREEN));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(SOFT));
            progress.setProgress(percent);
            body.addView(progress,FULL,p.dp(24));
        } else if(step==Step.READY) {
            LinearLayout report=p.column();
            report.setBackground(p.fill(WHITE,16));
            report.setPadding(p.dp(14),p.dp(14),p.dp(14),p.dp(14));
            body.addView(report,FULL,AUTO);
            report.addView(p.label("已整理 "+preview.exported()+" / "+preview.total()+" 章",18,GREEN,true));
            if(preview.total()>preview.exported())
                detail(p,report,"已跳过 "+(preview.total()-preview.exported())+" 章未下载或损坏的正文",true);
            if(epub) detail(p,report,"插图 "+preview.images()+" 处 · 缺图 "+preview.missing()+" 处",preview.missing()>0);
            if(preview.unknown()>0)
                detail(p,report,preview.unknown()+" 章未能核对"+(epub?"插图和":"")+"脚注",true);
            detail(p,report,preview.name()+"   ·   "+Formatter.formatFileSize(p,preview.file().length()),false);
            if(destination!=null) detail(p,body,"独立导入，不含原书进度和笔记。收件箱同名文件会被替换。",false);
            if(!wide) p.gap(actions,18);
            actions.addView(destination==null?p.button("选择保存位置",true,this::pick):
                    p.button("发送到 Kindle",true,this::send),FULL,AUTO);
        } else if(step==Step.FORMAT) {
            LinearLayout formats=p.row();
            TextView rich=p.button("EPUB",epub,()->{ if(!epub) { epub=true; render(); } });
            TextView plain=p.button("TXT",!epub,()->{ if(epub) { epub=false; render(); } });
            rich.setSelected(epub); plain.setSelected(!epub);
            p.add(formats,rich,0,AUTO,1);
            p.gap(formats,10);
            p.add(formats,plain,0,AUTO,1);
            body.addView(formats,FULL,AUTO);
            detail(p,body,epub?"收录本机已有的正文、插图和脚注。":"导出纯文本和脚注，不含插图。",false);
            detail(p,body,"只整理已存章节，跳过未下载或损坏的正文。",false);
            if(!notice.isEmpty()) detail(p,body,notice,true);
            if(!wide) p.gap(actions,18);
            actions.addView(p.button(destination==null?"开始导出":"整理章节",true,this::build),FULL,AUTO);
        } else if(step==Step.STOPPED) body.addView(p.label(notice,15,INK,false));
        else if(step==Step.RECEIPT) {
            body.addView(p.label(notice,16,INK,true));
            if(pending!=null) {
                p.gap(actions,14);
                actions.addView(p.button("重新核对",true,this::recheck),FULL,AUTO);
            }
        }
        else body.addView(p.label(epub?"EPUB 已保存到所选位置":"TXT 已保存到所选位置",15,GREEN,false));
        p.gap(actions,10);
        boolean finished=step==Step.SAVED || step==Step.STOPPED || step==Step.RECEIPT;
        actions.addView(p.button(finished?"完成":step==Step.SEND?"停止":"取消",finished && pending==null,this::close),FULL,AUTO);
        dialog.show();
        dialog.getWindow().setLayout(Math.min(width-p.dp(28),p.dp(wide?590:474)),AUTO);
    }

    private void detail(Page p,LinearLayout group,String text,boolean warning) {
        p.gap(group,9);
        group.addView(p.label(text,14,warning?0xffa4421f:SUB,false));
    }
    private void report(Step phase,int value,String label) {
        main.post(()->{
            if(closed || step!=phase) return;
            percent=value; count=label;
            if(progress!=null) progress.setProgress(value);
            if(counter!=null) counter.setText(label);
        });
    }

    private void build() {
        if(step!=Step.FORMAT || closed) return;
        step=Step.BUILD; percent=0; count="正在检查本机缓存…"; notice="";
        render();
        boolean rich=epub;
        builder=new Thread(()->{
            Result prepared=null;
            String error="无法生成文件，请检查本机存储后重试";
            try {
                ensureActive();
                int[] last={-1};
                prepared=OnlineExport.create(app,book,rich,destination!=null,checked->{
                    int n=checked*100/book.count;
                    if(n!=last[0]) {
                        last[0]=n;
                        report(Step.BUILD,n,"已检查 "+checked+" / "+book.count+" 章");
                    }
                });
                prepared.check(app);
                ensureActive();
            } catch(Exception | OutOfMemoryError failure) {
                if(prepared!=null) prepared.file().delete();
                prepared=null;
                if(failure instanceof Online.Problem) error=failure.getMessage();
            }
            Result made=prepared;
            String message=error;
            main.post(()->{
                builder=null;
                if(closed || revoked) {
                    if(made!=null) made.file().delete();
                } else if(made==null) failure(message);
                else { preview=made; step=Step.READY; render(); }
            });
        },"export-book");
        builder.start();
    }

    private void send() {
        if(closed || revoked || step!=Step.READY || destination==null) return;
        Result file=preview;
        preview=null;
        transfer(()->{
            try {
                checkSource(file);
                destination.reconnect();
                checkSource(file);
                try(FileInputStream in=new FileInputStream(file.file())) {
                    return BoxBookTransfer.send(destination,in,file.file().length(),file.name(),file.bookUrl(),
                            ()->checkSource(file),(value,label)->report(Step.SEND,value,label));
                }
            } finally {
                file.file().delete();
            }
        });
    }

    private void recheck() {
        if(closed || revoked || step!=Step.RECEIPT || pending==null) return;
        BoxBookTransfer.Key key=pending;
        transfer(()->BoxBookTransfer.check(destination,key));
    }

    private void transfer(java.util.concurrent.Callable<BoxBookTransfer.Result> job) {
        step=Step.SEND; percent=0; count=pending==null?"正在连接 Kindle…":"正在核对设备书架…";
        render();
        builder=new Thread(()->{
            BoxBookTransfer.Result receipt;
            try {
                receipt=job.call();
            } catch(Exception error) {
                receipt=new BoxBookTransfer.Result(error instanceof Online.Problem?
                        error.getMessage():BoxClient.error(error));
            }
            BoxBookTransfer.Result result=receipt;
            main.post(()->{
                builder=null;
                if(closed || revoked) return;
                pending=result.pending();
                notice=result.message();
                step=Step.RECEIPT;
                render();
            });
        },"box-send-book");
        builder.start();
    }

    private void pick() {
        if(step!=Step.READY || closed) return;
        boolean markdown=deviceNotes!=null?deviceNotes.markdown():notes && selection.markdown;
        String type=notes?(markdown?"text/markdown":"text/plain"):(epub?"application/epub+zip":"text/plain");
        String name=deviceNotes!=null?deviceNotes.filename():notes?ReaderNotes.filename(book,markdown):preview.name();
        Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type)
            .putExtra(Intent.EXTRA_TITLE,name);
        step=Step.PICK;
        pickerStarted=System.currentTimeMillis();
        detachViews();
        try { startActivityForResult(intent,CREATE); }
        catch(RuntimeException missing) { failure("找不到可用的文件保存位置"); }
    }
    @Override public void onActivityResult(int request,int result,Intent data) {
        if(request!=CREATE || step!=Step.PICK) return;
        Uri uri=data==null?null:data.getData();
        if(result!=Activity.RESULT_OK || uri==null) {
            failure("已取消保存");
            return;
        }
        step=Step.COPY; percent=0; count="正在保存…";
        Result file=preview;
        preview=null;
        render();
        new Thread(()->copy(uri,file),"save-book").start();
    }
    private void ensureActive() throws IOException {
        if(closed || revoked || account!=null && !account.equals(DavAccount.get(app).id)) throw new InterruptedIOException();
    }

    // Some pickers offer an explicit "replace" flow. Never truncate a file,
    // and never assume an existing or unidentifiable document is ours to delete.
    private boolean fresh(ContentResolver resolver,Uri uri) throws IOException {
        if(!"content".equals(uri.getScheme()) || !DocumentsContract.isDocumentUri(app,uri))
            throw new Online.Problem("请选择系统文件中的新文档");
        String[] fields={Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED,Document.COLUMN_FLAGS};
        try(Cursor row=resolver.query(uri,fields,null,null,null)) {
            if(row==null || !row.moveToFirst()) throw new IOException();
            long modified=row.getLong(1);
            if(row.getLong(0)>0 || modified>0 && modified/1000<pickerStarted/1000)
                throw new Online.Problem("已有文件不会被覆盖，请换一个文件名");
            if((row.getInt(2)&Document.FLAG_SUPPORTS_DELETE)==0)
                throw new Online.Problem("此位置不支持撤销保存，请选择本机文件夹");
            return !row.isNull(0) && row.getLong(0)==0 && modified>0;
        }
    }

    private void checkSource(Result file) throws IOException {
        ensureActive();
        if(deviceNotes!=null) return;
        if(!notes) {
            if(file==null) throw new Online.Problem("导出已中断，请重新导出");
            file.check(app);
            return;
        }
        if(selection==null) throw new Online.Problem("导出已中断，请重新导出");
        if(new Books(app).local(book.id)==null || book.kindle && !account.isEmpty() &&
                CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
            throw new Online.Problem("书架已变动，请重新导出");
        if(book.online!=null) book.online.requireCurrent(app);
        try { Marks.verifySelection(app,book.id,selection.rows); }
        catch(org.json.JSONException changed) {throw new Online.Problem("批注已变化，请重新导出");}
    }

    private long writeBook(Result file,java.io.OutputStream out) throws IOException {
        try(FileInputStream in=new FileInputStream(file.file())) {
            byte[] bytes=new byte[64*1024];
            long length=in.getChannel().size(),written=0;
            if(length<=0) throw new IOException();
            int last=-1;
            for(int n;(n=in.read(bytes))!=-1;) {
                ensureActive();
                out.write(bytes,0,n);
                written+=n;
                int value=(int)(100L*written/length);
                if(value!=last) {
                    report(Step.COPY,value,"正在保存 "+value+"%");
                    last=value;
                }
            }
            if(written!=length) throw new IOException();
            return length;
        }
    }

    private void copy(Uri uri,Result file) {
        ContentResolver resolver=app.getContentResolver();
        boolean created=false,saved=false,cleanupFailed=false;
        String message="保存失败，请检查空间或选择其他位置";
        try {
            created=fresh(resolver,uri);
            // "rw" requests a descriptor without truncation. Recheck the
            // actual file before writing, independently of the provider's query.
            try(ParcelFileDescriptor fd=resolver.openFileDescriptor(uri,"rw")) {
                if(fd==null) throw new IOException();
                long size=fd.getStatSize();
                if(size>0) {
                    created=false;
                    throw new Online.Problem("已有文件不会被覆盖，请换一个文件名");
                }
                if(size<0 || !created && android.system.Os.fstat(fd.getFileDescriptor()).st_mtime<pickerStarted/1000)
                    throw new Online.Problem("无法确认这是新文件，请选择本机文件夹");
                created=true;
                checkSource(file);
                try(var out=new ParcelFileDescriptor.AutoCloseOutputStream(fd)) {
                    long length;
                    if(notes) {
                        if(deviceNotes!=null) deviceNotes.write(out);
                        else ReaderNotes.write(out,book,selection.rows,selection.markdown,selection.kind);
                        length=out.getChannel().position();
                    } else length=writeBook(file,out);
                    out.flush();
                    fd.getFileDescriptor().sync();
                    if(length<=0 || fd.getStatSize()!=length) throw new IOException();
                }
            }
            checkSource(file);
            saved=true;
        } catch(Exception | OutOfMemoryError failure) {
            if(failure instanceof Online.Problem) message=failure.getMessage();
        } finally {
            if(file!=null) file.file().delete();
            if(created && !saved) {
                boolean removed=false;
                try { removed=DocumentsContract.deleteDocument(resolver,uri); }
                catch(Exception ignored) {}
                if(!removed) {
                    cleanupFailed=true;
                    message="保存中断，文件提供方未能清理，请检查所选位置";
                }
            }
        }
        String error=saved?null:message;
        boolean cleanupWarning=cleanupFailed;
        main.post(()->{
            if(cleanupWarning && (closed || revoked))
                android.widget.Toast.makeText(app,error,android.widget.Toast.LENGTH_LONG).show();
            if(closed) return;
            if(error!=null) failure(error);
            else { step=Step.SAVED; render(); }
        });
    }
}
