// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import static org.legado.plus.Page.*;

/** Keep an explicit paste and its preview in memory across rotation only. */
@SuppressWarnings("deprecation")
public final class BookLinkPanel extends Fragment {
    private static final String TAG="book-link";
    private final Handler main=new Handler(Looper.getMainLooper());
    private Context app;
    private String account,text="",error="";
    private BookLink session;
    private BookLink.Preview book;
    private boolean menu,duplicate,added,closed;
    private Thread worker;
    private Dialog dialog;
    private EditText input;
    private View host;
    private final View.OnLayoutChangeListener resize=(v,l,t,r,b,ol,ot,or,ob)->{
        if(r-l!=or-ol) fit(r-l);
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener watch=(prefs,key)->{
        if(!current()) close();
    };

    static void open(HomeActivity page,boolean chooseMethod) {
        FragmentManager fm=page.getFragmentManager();
        if(page.isFinishing() || page.isDestroyed() || fm.isStateSaved() || fm.findFragmentByTag(TAG)!=null) return;
        BookLinkPanel panel=new BookLinkPanel();
        panel.account=DavAccount.get(page).id;
        panel.menu=chooseMethod;
        fm.beginTransaction().add(panel,TAG).commitNow();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRetainInstance(true);
        app=getActivity().getApplicationContext();
        if(current()) DavAccount.prefs(app).registerOnSharedPreferenceChangeListener(watch);
    }
    @Override public void onResume() {
        super.onResume();
        if(closed || !current()) { close(); return; }
        host=getActivity().getWindow().getDecorView();
        host.addOnLayoutChangeListener(resize);
        render();
    }
    @Override public void onPause() {
        if(host!=null) host.removeOnLayoutChangeListener(resize);
        host=null;
        if(input!=null) text=input.getText().toString();
        detachViews();
        super.onPause();
    }
    @Override public void onDestroy() { dispose(); super.onDestroy(); }

    private boolean current() { return account!=null && account.equals(DavAccount.get(app).id); }
    private void detachViews() {
        if(dialog!=null) dialog.dismiss();
        dialog=null;
        input=null;
    }
    private void dispose() {
        if(closed) return;
        closed=true;
        DavAccount.prefs(app).unregisterOnSharedPreferenceChangeListener(watch);
        if(worker!=null) worker.interrupt();
        worker=null;
        detachViews();
        text=error="";
        session=null;
        book=null;
    }
    private void close() {
        dispose();
        FragmentManager fm=getFragmentManager();
        if(fm!=null && !fm.isDestroyed()) fm.beginTransaction().remove(this).commitAllowingStateLoss();
    }

    private void edit() {
        if(closed || worker!=null) return;
        menu=duplicate=false;
        error="";
        session=null;
        book=null;
        render();
    }

    private void submit(boolean confirm) {
        if(closed || menu || worker!=null || confirm!=(book!=null) || duplicate || !current()) return;
        if(!confirm) text=input.getText().toString();
        String request=text;
        BookLink verified=session;
        BookLink.Preview selected=book;
        error="";
        worker=new Thread(()->{
            Thread owner=Thread.currentThread();
            if(!current() || owner.isInterrupted()) {
                main.post(()->{ if(worker==owner) close(); });
                return;
            }
            try {
                if(confirm) {
                    boolean saved=verified.add(selected);
                    main.post(()->finish(owner,verified,selected,saved,""));
                } else {
                    BookLink source=new BookLink(app);
                    BookLink.Preview result=source.preview(request);
                    main.post(()->finish(owner,source,result,false,""));
                }
            } catch(IOException | RuntimeException e) {
                String message=e instanceof Online.Problem?e.getMessage():
                        confirm?"未能加入书架，请稍后重试":"无法获取书籍详情或目录，请检查链接或稍后重试";
                main.post(()->finish(owner,verified,selected,false,message));
            }
        },"book-link");
        worker.start();
        render();
    }

    private void finish(Thread owner,BookLink verified,BookLink.Preview result,boolean saved,String message) {
        if(closed || worker!=owner) return;
        worker=null;
        if(!current()) { close(); return; }
        error=message;
        if(error.isEmpty()) {
            added=saved;
            duplicate=result.onShelf() || (book!=null && !saved);
            session=verified;
            book=result;
        } else {
            // A stale catalogue or source cannot be fixed by confirming the
            // same preview again. Keep the pasted text and retry from lookup.
            session=null;
            book=null;
            duplicate=false;
        }
        render();
    }

    private void render() {
        if(closed || !isResumed()) return;
        HomeActivity p=(HomeActivity)getActivity();
        if(p==null || p.isFinishing() || p.isDestroyed()) return;
        if(!current()) { close(); return; }
        if(added) { close(); p.linkAdded(); return; }
        detachViews();
        Dialog d=dialog=new Dialog(p,Page.dialogTheme);
        d.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        d.setCanceledOnTouchOutside(false);
        boolean saving=worker!=null && book!=null;
        d.setCancelable(!saving);
        d.setOnCancelListener(x->{ if(dialog==x) close(); });
        LinearLayout root=p.column(),body=p.column(),head=p.row();
        root.setPadding(p.dp(18),p.dp(6),p.dp(18),p.dp(16));
        root.setSaveEnabled(false);
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=29) root.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        d.setContentView(root);
        ScrollView scroll=new ScrollView(p);
        scroll.addView(body,FULL,AUTO);
        p.add(root,scroll,FULL,AUTO,1);
        String title=menu?"导入书籍":book==null?"通过链接添加":"确认书籍";
        p.add(head,p.label(title,19,INK,true),0,AUTO,1);
        head.setMinimumHeight(p.dp(48));
        if(!saving && !duplicate) {
            TextView cancel=p.label("取消",15,GREEN,false);
            cancel.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            cancel.setMinWidth(p.dp(48));
            cancel.setMinHeight(p.dp(48));
            p.action(cancel,null,()->{ if(dialog==d) close(); });
            head.addView(cancel,AUTO,AUTO);
        }
        body.addView(head,FULL,AUTO);
        if(menu) {
            method(p,body,"file","导入本地书",Publication.LABEL,()->{
                if(dialog==d) { close(); p.pick(); }
            });
            p.rule(body);
            method(p,body,"wifi","Wi-Fi 传书","接收书籍、字体、词典和书源",()->{
                if(dialog==d) { close(); p.wifiTransfer(); }
            });
            p.rule(body);
            method(p,body,"plus","通过链接添加","自动匹配已启用的书源",()->{ if(dialog==d) edit(); });
        } else if(worker!=null) {
            LinearLayout row=p.row();
            row.setMinimumHeight(p.dp(68));
            row.addView(new ProgressBar(p),p.dp(24),p.dp(24));
            p.gap(row,12);
            row.addView(p.label(saving?"正在加入书架…":"正在获取书籍详情和目录…",15,SUB,false));
            body.addView(row,FULL,AUTO);
        } else {
            if(!error.isEmpty()) {
                body.addView(p.label(error,14,Page.ERROR,false),FULL,AUTO);
                p.gap(body,10);
            }
            boolean confirm=book!=null;
            if(confirm) review(p,body); else field(p,body);
            p.gap(root,14);
            LinearLayout actions=p.row();
            if(confirm) {
                p.add(actions,p.button("修改链接",false,()->{ if(dialog==d) edit(); }),0,AUTO,1);
                p.gap(actions,10);
            }
            String next=duplicate?"关闭":!error.isEmpty()?"重试":confirm?"加入书架":"预览书籍";
            p.add(actions,p.button(next,true,()->{
                if(dialog!=d) return;
                if(duplicate) close(); else submit(confirm);
            }),0,AUTO,1.2f);
            root.addView(actions,FULL,AUTO);
        }
        d.show();
        fit(host.getWidth()>0?host.getWidth():p.getResources().getDisplayMetrics().widthPixels);
    }

    private void fit(int w) {
        if(dialog==null || w<=0) return;
        Page p=(Page)getActivity();
        dialog.getWindow().setLayout(Math.max(1,Math.min(w-p.dp(28),p.dp(468))),AUTO);
    }

    private static void method(Page p,LinearLayout parent,String icon,String name,String hint,Runnable click) {
        LinearLayout row=p.row(),text=p.column();
        row.setPadding(0,p.dp(14),0,p.dp(14));
        Glyph mark=new Glyph(p,icon,GREEN,21);
        mark.setBackground(p.fill(SOFT,13));
        row.addView(mark,p.dp(40),p.dp(40));
        p.gap(row,12);
        text.addView(p.label(name,16,INK,true));
        p.gap(text,4);
        text.addView(p.label(hint,13,SUB,false));
        p.add(row,text,0,AUTO,1);
        row.addView(new Glyph(p,"next",SUB,17),p.dp(24),p.dp(24));
        p.action(row,name,click);
        parent.addView(row,FULL,AUTO);
    }

    private void field(Page p,LinearLayout body) {
        input=new EditText(p);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE |
                InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setSaveEnabled(false);
        input.setGravity(Gravity.START|Gravity.TOP);
        input.setTextSize(16);
        input.setTextColor(INK);
        input.setHintTextColor(SUB);
        input.setHint("粘贴书籍链接或分享文字");
        input.setBackground(p.fill(SOFT,14));
        input.setPadding(p.dp(12),p.dp(12),p.dp(12),p.dp(12));
        input.setMinLines(2);
        input.setMaxLines(4);
        input.setText(text);
        input.setSelection(input.length());
        body.addView(input,FULL,AUTO);
        p.gap(body,9);
        body.addView(p.label("自动匹配已启用的书源，确认后才会加入书架。",13,SUB,false),FULL,AUTO);
    }

    private void review(Page p,LinearLayout body) {
        android.content.res.Configuration screen=p.getResources().getConfiguration();
        boolean wide=screen.screenHeightDp<400 && screen.screenWidthDp>=480;
        LinearLayout details=body,summary=body;
        if(wide) {
            LinearLayout columns=p.row();
            columns.setGravity(Gravity.TOP);
            details=p.column();
            summary=p.column();
            p.add(columns,details,0,AUTO,1);
            p.gap(columns,18);
            p.add(columns,summary,0,AUTO,1);
            body.addView(columns,FULL,AUTO);
        } else p.gap(body,6);
        if(duplicate) {
            details.addView(p.label("已在书架",15,GREEN,true));
            p.gap(details,6);
        }
        details.addView(p.label(book.name(),21,INK,true),FULL,AUTO);
        p.gap(details,5);
        details.addView(p.label(book.author().isEmpty()?"作者未知":book.author(),15,SUB,false),FULL,AUTO);
        p.gap(details,wide?8:13);
        LinearLayout meta=p.row();
        meta.setBackground(p.fill(SOFT,12));
        meta.setPadding(p.dp(12),p.dp(10),p.dp(12),p.dp(10));
        p.add(meta,p.label(book.sourceName(),14,GREEN,true),0,AUTO,1);
        p.gap(meta,8);
        TextView count=p.label("共 "+book.chapters()+" 章",14,GREEN,false);
        count.setMaxWidth(p.dp(110));
        meta.addView(count);
        details.addView(meta,FULL,AUTO);
        if(!wide) p.gap(summary,14);
        summary.addView(p.label("简介",15,INK,true));
        p.gap(summary,5);
        TextView intro=p.label(book.intro().isEmpty()?"暂无简介":book.intro(),14,SUB,false);
        intro.setLineSpacing(p.dp(3),1);
        summary.addView(intro,FULL,AUTO);
    }
}
