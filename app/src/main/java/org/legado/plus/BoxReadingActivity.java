// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

import static org.legado.plus.ReadingDashboard.duration;

/** One foreground screen per reading task. No polling, background keys or device administration. */
public final class BoxReadingActivity extends Page {
    static final int SEND=0, REMOTE=1, SHELF=2, NOTES=3, STATS=4, SOURCES=5;
    private static final String[] TITLES={"传书到 Kindle","遥控翻页","设备书架","笔记划线","阅读统计","设备书源"};
    private static final int PICK=605;
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private BoxClient device;
    private Books books;
    private int mode;
    private LinearLayout body;
    private TextView status;
    private BoxNotesView notes;
    private BoxShelfView shelf;
    private LinearLayout header;
    private boolean wideTools;
    private boolean busy,remoteReady;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        device=BoxClient.saved(this,getIntent().getStringExtra("id"));
        mode=getIntent().getIntExtra("mode",-1);
        if(device==null || mode<0 || mode>=TITLES.length) { finish(); return; }
        if(mode==SHELF || mode==SEND) books=new Books(this);
        LinearLayout root=root();
        LinearLayout bar=row();
        header=bar;
        bar.setPadding(dp(6),dp(7),dp(6),dp(7));
        tool(bar,"back","返回 Kindle",this::finish);
        TextView title=line(mode==NOTES && getIntent().hasExtra("bookId")?"本书笔记":TITLES[mode],19,INK,true);
        title.setGravity(Gravity.CENTER);
        add(bar,title,0,AUTO,1);
        if(mode==NOTES) tool(bar,"search","搜索笔记",()->{ if(notes!=null && !busy) notes.search(); });
        if(mode==SHELF) tool(bar,"search","搜索设备书架",()->{ if(shelf!=null && !busy) shelf.search(); });
        tool(bar,"refresh","重新加载",this::load);
        root.addView(bar);
        rule(root);
        status=label("",14,GREEN,false);
        status.setPadding(dp(20),dp(12),dp(20),dp(12));
        status.setBackgroundColor(SOFT);
        root.addView(status);
        body=column();
        body.setPadding(dp(18),dp(14),dp(18),dp(10));
        add(root,body,FULL,0,1);
        layoutTools();
        load();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        layoutTools();
    }

    private void layoutTools() {
        if((mode!=NOTES && mode!=SHELF) || header==null) return;
        android.content.res.Configuration c=getResources().getConfiguration();
        boolean wide=c.screenWidthDp>=540 && c.screenHeightDp<460;
        if(wide==wideTools) return;
        wideTools=wide;
        ((ViewGroup)status.getParent()).removeView(status);
        status.setMaxLines(wide?1:2);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        int v=dp(wide?4:12);
        status.setPadding(dp(12),v,dp(12),v);
        if(wide) header.addView(status,2,new LinearLayout.LayoutParams(0,AUTO,1.6f));
        else ((LinearLayout)body.getParent()).addView(status,2,new LinearLayout.LayoutParams(FULL,AUTO));
        header.setPadding(dp(6),dp(wide?0:7),dp(6),dp(wide?0:7));
        body.setPadding(dp(18),dp(wide?5:14),dp(18),dp(wide?0:10));
        if(notes!=null) notes.resize(wide);
        if(shelf!=null) shelf.resize(wide);
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        if(device!=null) device.cancel();
        super.onDestroy();
    }

    private interface Work { Runnable perform() throws Exception; }

    boolean canUse(BoxNotesView view) {
        return !busy && notes==view && !isFinishing() && !isDestroyed();
    }

    boolean canUse(BoxShelfView view) {
        return !busy && shelf==view && !isFinishing() && !isDestroyed();
    }

    void info(String text) {
        status.setText(text.isEmpty()?device.name:device.name+"  ·  "+text);
    }

    private void run(String text,Work work) {
        run(text,work,false);
    }

    private void run(String text,Work work,boolean refreshing) {
        if(busy) return;
        busy=true;
        info(text);
        io.execute(()->{
            try {
                Runnable done=work.perform();
                runOnUiThread(()->{
                    if(isFinishing() || isDestroyed()) return;
                    busy=false;
                    info("");
                    done.run();
                });
            } catch(Exception error) {
                runOnUiThread(()->{
                    if(isFinishing() || isDestroyed()) return;
                    busy=false;
                    info(BoxClient.error(error));
                    if(error instanceof BoxClient.PairAgain) {
                        remoteReady=false;
                        notes=null;
                        shelf=null;
                        body.removeAllViews();
                        body.addView(button("返回重新连接",false,this::finish));
                    } else if(shelf!=null && refreshing) {
                        shelf.refreshFailed();
                    } else if(notes!=null) {
                        notes.refreshFailed();
                    } else if(body.getChildCount()==0) body.addView(button("重试",false,this::load));
                });
            }
        });
    }

    private void load() {
        if(busy) return;
        remoteReady=false;
        if(notes==null && shelf==null) body.removeAllViews();
        run("正在连接…",()->{
            device.reconnect();
            switch(mode) {
                case SEND:
                    List<Books.Book> local=new ArrayList<>();
                    for(Books.Book b:CloudShelf.visible(this,books.list()))
                        if(!b.cloud && !b.temporary && (b.online!=null?b.online.hasCachedText():books.original(b)!=null))
                            local.add(b);
                    return ()->sendPage(local);
                case REMOTE:
                    JSONObject light=null;
                    try { light=device.get("device/light").optJSONObject("light"); }
                    catch(BoxClient.PairAgain e) { throw e; }
                    catch(Exception unsupported) { /* A light is optional. */ }
                    JSONObject controls=light;
                    return ()->remote(controls);
                case STATS:
                    JSONObject stats=device.get("reading-stats");
                    return ()->statistics(stats);
                case NOTES:
                    String requested=getIntent().getStringExtra("bookId");
                    String endpoint=requested==null?"annotations":
                            "shelf/annotations?id="+java.net.URLEncoder.encode(requested,"UTF-8");
                    BoxNotes snapshot=new BoxNotes(device.get(endpoint),requested);
                    return ()->{
                        if(notes==null) notes=new BoxNotesView(this,body,wideTools);
                        notes.show(snapshot);
                    };
                case SHELF:
                    BoxShelf data=new BoxShelf(this,books,device.get("shelf"));
                    return ()->{
                        shelf=new BoxShelfView(this,body,wideTools,data,shelf);
                        shelf.render(false);
                    };
                default:
                    JSONArray items=device.get("sources").optJSONArray("items");
                    return ()->catalog(items==null?new JSONArray():items);
            }
        },true);
    }

    interface Item { View make(int position); }

    ListView list(int count,String empty,Item item) {
        if(count==0) {
            gap(body,20);
            body.addView(label(empty,15,SUB,false));
            return null;
        }
        ListView list=new ListView(this);
        list.setDivider(null);
        list.setAdapter(new BaseAdapter(){
            public int getCount() { return count; }
            public Object getItem(int i) { return i; }
            public long getItemId(int i) { return i; }
            public View getView(int i,View old,ViewGroup parent) { return item.make(i); }
        });
        add(body,list,FULL,0,1);
        return list;
    }

    View entry(String title,String detail,String tag,Runnable click) {
        return entry(title,detail,tag,"",click);
    }

    View entry(String title,String detail,String tag,String progress,Runnable click) {
        LinearLayout cell=column();
        LinearLayout row=row();
        row.setPadding(0,dp(15),0,dp(15));
        LinearLayout lines=column();
        TextView heading=label(title,16,INK,true);
        heading.setMaxLines(2);
        heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        lines.addView(heading);
        if(!detail.isEmpty()) {
            gap(lines,6);
            TextView text=label(detail,14,SUB,false);
            text.setMaxLines(4);
            text.setEllipsize(android.text.TextUtils.TruncateAt.END);
            lines.addView(text);
        }
        add(row,lines,0,AUTO,1);
        gap(row,12);
        if(progress.isEmpty()) row.addView(label(tag,14,GREEN,true));
        else {
            LinearLayout state=column();
            state.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            state.addView(label(tag,14,GREEN,true),AUTO,AUTO);
            gap(state,5);
            state.addView(label(progress,13,SUB,false),AUTO,AUTO);
            row.addView(state,AUTO,AUTO);
        }
        cell.addView(row);
        rule(cell);
        if(click!=null) action(cell,null,click);
        return cell;
    }

    void searchDialog(String title,String hint,String query,java.util.function.Consumer<String> submit) {
        EditText input=new EditText(this);
        input.setSingleLine();
        input.setHint(hint);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(128)});
        input.setText(query);
        input.selectAll();
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        LinearLayout field=column();
        field.setPadding(dp(20),dp(8),dp(20),0);
        field.addView(input);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(title).setView(field)
                .setPositiveButton("搜索",(d,i)->submit.accept(input.getText().toString().trim()))
                .setNegativeButton("取消",null).create();
        input.setOnEditorActionListener((v,id,event)->{
            if(id!=EditorInfo.IME_ACTION_SEARCH) return false;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            return true;
        });
        input.requestFocus();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void catalog(JSONArray items) {
        body.addView(button("合并书源文件",false,this::pick));
        gap(body,10);
        info(items.length()+" 个");
        list(items.length(),"暂无书源",i->{
            JSONObject item=items.optJSONObject(i);
            if(item==null) return label("无法读取此条目",14,SUB,false);
            return entry(item.optString("name"),item.optString("group"),item.optBoolean("enabled")?"已启用":"已停用",null);
        });
    }

    private BoxShelf.Access current(String owner,BoxShelf.Book book) {
        if(!owner.equals(DavAccount.get(this).id)) return null;
        return BoxShelf.access(books,CloudShelf.journal(this,owner),book);
    }

    void bookDetails(String owner,BoxShelf.Row row) {
        BoxShelf.Book book=row.book();
        BoxShelf.Access state=current(owner,book);
        if(state==null) { finish(); return; }
        if(state!=row.access()) shelf.update(book.url(),state);
        String detail=book.detail();
        String summary=detail+(detail.isEmpty()?"":"\n")+"Kindle  ·  "+book.progress();
        if(!book.intro().isEmpty()) summary+="\n\n"+book.intro();
        switch(state) {
            case PHONE -> summary+="\n\n手机已有这本书，按手机书架的进度打开。跨端进度由 WebDAV 同步。";
            case REMOVED -> summary+="\n\n这本书已从手机书架移出。";
            case CLOUD -> summary+="\n\n这本书仅在云端，可通过 WebDAV 同步到手机。";
            case RECORD -> summary+="\n\n工具箱未提供可供校验和下载的原书。";
            case DOWNLOAD -> { }
        }
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle(book.name())
                .setMessage(summary).setNegativeButton("关闭",null);
        if(!book.id().isEmpty()) dialog.setNeutralButton("本书笔记",(d,n)->
                startActivity(new Intent(this,BoxReadingActivity.class).putExtra("id",device.id)
                        .putExtra("mode",NOTES).putExtra("bookId",book.id())));
        if(state==BoxShelf.Access.PHONE) dialog.setPositiveButton("在手机阅读",(d,n)->{
            if(current(owner,book)!=BoxShelf.Access.PHONE) { info("手机书架已变动，请重新选择"); return; }
            setResult(RESULT_OK,new Intent().putExtra("original",book.url()).putExtra("owner",owner));
            finish();
        });
        if(state==BoxShelf.Access.DOWNLOAD) dialog.setPositiveButton("下载到手机",(d,n)->run("正在下载…",()->{
            device.reconnect();
            BoxShelf.Access before=current(owner,book);
            if(before!=BoxShelf.Access.DOWNLOAD) throw new BoxClient.Problem("手机书架已变动，请重新选择");
            device.receive(books,book);
            BoxShelf.Access after=current(owner,book);
            return ()->{
                if(after==null) { finish(); return; }
                shelf.update(book.url(),after);
                info(after==BoxShelf.Access.PHONE?"已保存到手机书架":"手机书架已变动，请重新选择");
            };
        }));
        dialog.show();
    }

    private void statistics(JSONObject data) {
        LinearLayout card=column();
        card.setBackground(fill(SOFT,18));
        int p=dp(18);
        card.setPadding(p,p,p,p);
        card.addView(label("今日阅读",14,GREEN,true));
        gap(card,6);
        card.addView(label(duration(data.optLong("todaySec")),28,INK,true));
        gap(card,16);
        LinearLayout totals=row();
        String[] periods={"本周","本月","累计"};
        String[] keys={"weekSec","monthSec","totalSec"};
        for(int i=0;i<3;i++) {
            LinearLayout cell=column();
            cell.addView(label(periods[i],13,SUB,false));
            gap(cell,4);
            cell.addView(label(duration(data.optLong(keys[i])),14,INK,true));
            add(totals,cell,0,AUTO,1);
        }
        card.addView(totals);
        body.addView(card);
        gap(body,20);
        body.addView(label("单本阅读时长",17,INK,true));
        JSONArray books=data.optJSONArray("books");
        list(books==null?0:books.length(),"还没有阅读记录",i->{
            JSONObject b=books.optJSONObject(i);
            if(b==null) return label("未知书籍",14,SUB,false);
            return entry(b.optString("name"),b.optString("author"),duration(b.optLong("totalSec")),null);
        });
    }

    private void remote(JSONObject light) {
        remoteReady=true;
        info("在 Kindle 上打开书籍后使用");
        LinearLayout controls=row();
        TextView prev=button("上一页",false,()->turn(false));
        TextView next=button("下一页",true,()->turn(true));
        controls.setGravity(Gravity.CENTER);
        add(controls,prev,0,FULL,1);
        gap(controls,12);
        add(controls,next,0,FULL,1);
        add(body,controls,FULL,0,1);
        gap(body,16);
        body.addView(label("此页可用手机音量键翻页，音量减翻下一页。",14,SUB,false));
        if(light!=null && light.optBoolean("hasFrontlight"))
            slider("亮度","frontlight",light.optInt("frontlight"),light.optInt("maxFrontlight",24));
        if(light!=null && light.optBoolean("hasWarmth"))
            slider("色温","warmth",light.optInt("warmth"),light.optInt("maxWarmth",24));
        gap(body,12);
    }

    private void turn(boolean forward) {
        if(!remoteReady || busy) return;
        run("翻页中…",()->{
            JSONObject result=device.post("device/turn-page",new JSONObject().put("direction",forward?"next":"prev"));
            return ()->info(result.optString("message","已翻页"));
        });
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key=event.getKeyCode();
        if(remoteReady && (key==KeyEvent.KEYCODE_VOLUME_UP || key==KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if(event.getAction()==KeyEvent.ACTION_DOWN && event.getRepeatCount()==0) turn(key==KeyEvent.KEYCODE_VOLUME_DOWN);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private void slider(String label,String key,int value,int max) {
        if(value<0 || max<1) return;
        gap(body,16);
        TextView caption=label(label+"  "+value,15,INK,true);
        body.addView(caption);
        SeekBar bar=new SeekBar(this);
        bar.setMax(Math.min(24,max));
        bar.setProgress(value);
        body.addView(bar,FULL,dp(48));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            int prior=bar.getProgress();
            public void onStartTrackingTouch(SeekBar v) {}
            public void onProgressChanged(SeekBar v,int n,boolean user) { caption.setText(label+"  "+n); }
            public void onStopTrackingTouch(SeekBar v) {
                int n=v.getProgress();
                v.setProgress(prior);
                if(!busy && n!=prior) run("正在调节"+label,()->{
                    device.post("device/light",new JSONObject().put(key,n));
                    return ()->{ prior=n; v.setProgress(n); info(label+"已调整"); };
                });
            }
        });
    }

    private void sendPage(List<Books.Book> local) {
        body.addView(button("从手机文件选择",true,this::pick));
        gap(body,8);
        body.addView(label("支持 TXT、EPUB、MOBI 和 AZW3，发送原文件。",13,SUB,false));
        gap(body,20);
        body.addView(label("手机书架",17,INK,true));
        if(local.stream().anyMatch(b->b.online!=null)) {
            gap(body,6);
            body.addView(label("连载只发送手机已存章节，可选 EPUB 或 TXT。",13,SUB,false));
        }
        list(local.size(),"手机上暂无可发送的书。连载请先下载章节。",i->{
            Books.Book book=local.get(i);
            if(book.online!=null) {
                String source=ReaderNotes.label(book.online.sourceName,"在线连载");
                return entry(book.title,book.author.isEmpty()?source:book.author+" · "+source,"整理连载 ›",()->{
                    if(!busy) ExportPanel.sendToKindle(this,book,device.id);
                });
            }
            String type=book.format.toLowerCase(Locale.ROOT);
            String title=book.title.replaceAll("[/\\\\\\p{Cntrl}]","_");
            String name=title.toLowerCase(Locale.ROOT).endsWith("."+type)?title:title+"."+type;
            return entry(book.title,book.author,type.toUpperCase(Locale.ROOT),()->confirm(name,null,book,0));
        });
    }

    private void pick() {
        if(!busy) startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*"),PICK);
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=PICK || result!=RESULT_OK || data==null) return;
        Uri uri=data.getData();
        if(uri==null || !"content".equals(uri.getScheme())) { info("无法读取文件"); return; }
        run("正在检查文件…",()->{
            try(Cursor cursor=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)) {
                if(cursor==null || !cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1))
                    throw new BoxClient.Problem("请先下载文件到手机");
                String name=cursor.getString(0);
                long size=cursor.getLong(1);
                if(!name.matches("[^/\\\\\\p{Cntrl}]+") || !name.toLowerCase(Locale.ROOT).matches(
                        mode==SOURCES?".+\\.json":".+\\.(txt|epub|mobi|azw3)"))
                    throw new BoxClient.Problem(mode==SOURCES?"请选择书源 JSON 文件":"请选择 TXT、EPUB、MOBI 或 AZW3");
                return ()->confirm(name,uri,null,size);
            }
        });
    }

    private void confirm(String name,Uri uri,Books.Book book,long length) {
        if(busy) return;
        boolean source=mode==SOURCES;
        String owner=DavAccount.get(this).id;
        String warning=source?"将按地址合并书源并更新重复项，请只发送信任的 JSON。":"收件箱中的同名文件会被替换。";
        new AlertDialog.Builder(this).setTitle(source?"合并到 "+device.name+"？":"发送到 "+device.name+"？")
                .setMessage(name+"\n\n"+warning).setNegativeButton("取消",null)
                .setPositiveButton(source?"合并":"发送",(d,i)->run("正在发送…",()->{
                    device.reconnect();
                    checkBook(book,owner);
                    File file=book==null?null:books.original(book);
                    if(book!=null && file==null) throw new BoxClient.Problem("手机上的原书已移除");
                    long size=file==null?length:file.length();
                    final JSONObject data;
                    try(InputStream in=file!=null?new FileInputStream(file):getContentResolver().openInputStream(uri)) {
                        if(in==null) throw new BoxClient.Problem("无法打开文件");
                        if(!source) {
                            BoxBookTransfer.Result receipt=BoxBookTransfer.send(device,in,size,name,book==null?null:book.id,
                                    ()->checkBook(book,owner),(pct,text)->runOnUiThread(()->info(text)));
                            return ()->showReceipt(receipt);
                        }
                        data=device.send(in,size,name,true,n->runOnUiThread(()->info(
                                n==size?"正在等待 Kindle 合并书源…":"已发送 "+(100*n/size)+"%")));
                    }
                    String result=sourceReceipt(data);
                    // The merge already succeeded. A failed list refresh must not prompt a second upload.
                    try {
                        JSONArray items=device.get("sources").getJSONArray("items");
                        return ()->{ body.removeAllViews(); catalog(items); info(result); };
                    } catch(Exception stale) {
                        return ()->info(result+"，请刷新列表");
                    }
                })).show();
    }

    private void checkBook(Books.Book book,String owner) throws BoxClient.Problem {
        if(book==null) return;
        Books.Book current=books.local(book.id);
        if(current==null || current.temporary || !DavAccount.get(this).id.equals(owner) ||
                CloudShelf.journal(this,owner).getBoolean("hidden:"+CloudShelf.id(book.id),false))
            throw new BoxClient.Problem("账号或书架已变动，请刷新后重试");
    }

    private void showReceipt(BoxBookTransfer.Result receipt) {
        info(receipt.message());
        if(receipt.pending()==null) return;
        new AlertDialog.Builder(this).setTitle(device.name).setMessage(receipt.message())
                .setNegativeButton("关闭",null)
                .setPositiveButton("重新核对",(d,i)->run("正在核对设备书架…",()->{
                    BoxBookTransfer.Result checked=BoxBookTransfer.check(device,receipt.pending());
                    return ()->showReceipt(checked);
                })).show();
    }

    private static String sourceReceipt(JSONObject data) {
        String result=data.optBoolean("autoImported")?"已导入":"已送达，请在 Kindle 上导入";
        result+=" · 新增 "+data.optInt("added")+"，更新 "+data.optInt("updated");
        if(data.optInt("skipped")>0) result+="，跳过 "+data.optInt("skipped");
        return result;
    }
}
