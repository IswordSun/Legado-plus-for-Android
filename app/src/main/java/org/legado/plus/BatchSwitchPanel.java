// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import org.legado.plus.Books.Book;
import static org.legado.plus.Page.*;

/** A single user-confirmed run survives rotation, without retaining a shelf or a dialog. */
@SuppressWarnings("deprecation")
public final class BatchSwitchPanel extends Fragment {
    private enum Step { CHOOSE, CONFIRM, RUNNING, RESULT }
    private static final String TAG="batch-switch";
    private final Handler main=new Handler(Looper.getMainLooper());
    private final AtomicBoolean pending=new AtomicBoolean();
    private Context app;
    private BatchSwitch batch;
    private List<Sources.Item> sources;
    private Sources.Item target;
    private String query="",error="";
    private Step step=Step.CHOOSE;
    private boolean closed,stopping;
    private Thread worker;
    private Dialog dialog;
    private ListView list;
    private BooksAdapter bookRows;
    private TextView summary,stop;
    private ProgressBar progress;
    private int first,offset;
    private View host;
    private final View.OnLayoutChangeListener resize=(v,l,t,r,b,ol,ot,or,ob)->{
        // A width change inside the same Android resource bucket may leave the
        // activity alive. Fit the existing window without losing text or focus.
        if(r-l!=or-ol || b-t!=ob-ot) fit(r-l,b-t);
    };
    private final SharedPreferences.OnSharedPreferenceChangeListener watch=(prefs,key)->{
        if(!current()) close();
    };

    static void open(HomeActivity page,List<Book> selected) {
        FragmentManager fm=page.getFragmentManager();
        if(page.isFinishing() || page.isDestroyed() || fm.isStateSaved() ||
                selected.isEmpty() || fm.findFragmentByTag(TAG)!=null) return;
        BatchSwitchPanel panel=new BatchSwitchPanel();
        panel.batch=new BatchSwitch(page.getApplicationContext(),selected);
        fm.beginTransaction().add(panel,TAG).commit();
    }
    static boolean started(HomeActivity page) {
        Fragment entry=page.getFragmentManager().findFragmentByTag(TAG);
        return entry instanceof BatchSwitchPanel panel && (panel.step==Step.RUNNING || panel.step==Step.RESULT);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRetainInstance(true);
        app=getActivity().getApplicationContext();
        // Never replay a prior confirmation on process recreation.
        if(!current()) return;
        DavAccount.prefs(app).registerOnSharedPreferenceChangeListener(watch);
        load();
    }
    @Override public void onResume() {
        super.onResume();
        host=getActivity().getWindow().getDecorView();
        host.addOnLayoutChangeListener(resize);
        render();
    }
    @Override public void onPause() {
        host.removeOnLayoutChangeListener(resize);
        host=null;
        if(list!=null && list.getChildCount()>0) {
            first=list.getFirstVisiblePosition();
            offset=list.getChildAt(0).getTop();
        }
        detachViews();
        super.onPause();
    }
    @Override public void onDestroy() { dispose(); super.onDestroy(); }

    private boolean current() { return batch!=null && batch.account.equals(DavAccount.get(app).id); }
    private void detachViews() {
        if(dialog!=null) dialog.dismiss();
        dialog=null;
        list=null;
        bookRows=null;
        progress=null;
        summary=stop=null;
    }
    private void dispose() {
        if(closed) return;
        closed=true;
        DavAccount.prefs(app).unregisterOnSharedPreferenceChangeListener(watch);
        detachViews();
        if(worker!=null) {
            if(step==Step.RUNNING) batch.stop();
            worker.interrupt();
            worker=null;
        }
    }
    private void close() {
        if(closed) return;
        dispose();
        FragmentManager fm=getFragmentManager();
        if(fm!=null && !fm.isDestroyed()) fm.beginTransaction().remove(this).commitAllowingStateLoss();
    }
    private void back() {
        if(step==Step.CONFIRM) show(Step.CHOOSE);
        else if(step!=Step.RUNNING) close();
    }
    private void show(Step next) {
        first=offset=0;
        step=next;
        render();
    }

    private void load() {
        if(worker!=null || closed) return;
        error="";
        worker=new Thread(()->{
            try {
                List<Sources.Item> choices=batch.sources();
                main.post(()->{ sources=choices;worker=null;render(); });
            } catch(Exception e) {
                String message=e instanceof Online.Problem?e.getMessage():"无法读取书源，请稍后重试";
                main.post(()->{ error=message;worker=null;render(); });
            }
        },"batch-sources");
        worker.start();
        render();
    }
    private void start(boolean retry) {
        if(worker!=null || closed || !current()) return;
        stopping=false;
        worker=new Thread(()->{
            batch.run(target,retry,this::changed);
            main.post(()->{
                if(closed) return;
                worker=null;
                show(Step.RESULT);
                if(isResumed() && current()) ((HomeActivity)getActivity()).shelfChanged(true);
            });
        },"batch-switch");
        worker.start();
        show(Step.RUNNING);
        // Leave multi-selection in the current group as soon as the user
        // confirms. The batch owns a snapshot, independent of future refreshes.
        ((HomeActivity)getActivity()).shelfChanged(true);
    }
    private void changed() {
        // Consecutive local skips may report many updates in a single frame.
        if(pending.compareAndSet(false,true)) main.post(()->{
            pending.set(false);
            if(step==Step.RUNNING && list!=null) updateRows();
        });
    }
    private void stop() {
        if(stopping || step!=Step.RUNNING) return;
        stopping=true;
        batch.stop();
        stop.setText("正在完成本书…");
        stop.setEnabled(false);
    }

    private void render() {
        if(closed || !isResumed()) return;
        HomeActivity p=(HomeActivity)getActivity();
        if(p==null || p.isFinishing() || p.isDestroyed()) return;
        if(!current()) { close(); return; }
        detachViews();
        dialog=new Dialog(p,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(step!=Step.RUNNING);
        dialog.setOnCancelListener(d->{ if(dialog==d) back(); });
        LinearLayout body=p.column(),head=p.row();
        body.setPadding(p.dp(16),p.dp(6),p.dp(16),p.dp(14));
        dialog.setContentView(body);
        String title=switch(step) {
            case CHOOSE -> "批量换源";
            case CONFIRM -> "确认换源";
            case RUNNING -> "正在换源";
            case RESULT -> "换源结果";
        };
        if(step==Step.CONFIRM) p.tool(head,"back","返回",this::back);
        p.add(head,p.line(title,19,INK,true),0,AUTO,1);
        head.setMinimumHeight(p.dp(46));
        if(step==Step.CHOOSE || step==Step.CONFIRM) {
            TextView cancel=p.line("取消",15,GREEN,false);
            p.action(cancel,null,this::close);
            cancel.setGravity(Gravity.CENTER);
            head.addView(cancel,p.dp(50),p.dp(48));
        }
        body.addView(head,FULL,AUTO);
        if(sources==null || sources.isEmpty()) {
            String text=worker!=null?"正在读取书源…":error.isEmpty()?"暂无可用书源，请在发现页启用书源。":error;
            body.addView(p.label(text,15,SUB,false));
            p.gap(body,12);
            if(worker==null) body.addView(p.button("重试",true,this::load),FULL,AUTO);
        } else {
            list=new ListView(p);
            list.setDivider(null);
            list.setFastScrollEnabled((step==Step.CHOOSE?sources.size():batch.books.size())>60);
            if(step==Step.CHOOSE) choose(p,body);
            else books(p,body);
            list.setSelectionFromTop(first,offset);
        }
        dialog.show();
        android.util.DisplayMetrics metrics=p.getResources().getDisplayMetrics();
        fit(host.getWidth()>0?host.getWidth():metrics.widthPixels,
                host.getHeight()>0?host.getHeight():metrics.heightPixels);
    }

    private void fit(int w,int h) {
        if(dialog==null || w<=0 || h<=0) return;
        Page p=(Page)getActivity();
        int width=Math.max(1,Math.min(w-p.dp(28),p.dp(502)));
        int height=AUTO;
        if(list!=null) {
            boolean choose=step==Step.CHOOSE;
            int count=choose?sources.size():batch.books.size();
            int desired=(choose?155:218)+Math.min(count,7)*62;
            float font=Math.max(1,p.getResources().getConfiguration().fontScale);
            height=Math.max(1,Math.min(h-p.dp(76),p.dp(Math.min(552,desired*font))));
        }
        dialog.getWindow().setLayout(width,height);
    }

    private void choose(Page p,LinearLayout body) {
        LinearLayout row=p.row();
        row.setBackground(p.fill(SOFT,14));
        row.setPadding(p.dp(12),0,p.dp(4),0);
        row.addView(new Glyph(p,"search",SUB,18),p.dp(18),p.dp(46));
        EditText input=new EditText(p);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(INK);
        input.setHintTextColor(SUB);
        input.setBackground(null);
        input.setPadding(p.dp(8),0,p.dp(4),0);
        input.setHint("搜索书源或分组");
        input.setContentDescription("搜索书源或分组");
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_EXTRACT_UI|
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setText(query);
        input.setSelection(query.length());
        input.setOnEditorActionListener((v,a,k)->{
            p.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(v.getWindowToken(),0);
            return true;
        });
        p.add(row,input,0,AUTO,1);
        TextView clear=p.line("清除",14,GREEN,true);
        clear.setGravity(Gravity.CENTER);
        clear.setVisibility(query.isEmpty()?View.GONE:View.VISIBLE);
        p.action(clear,null,()->input.setText(""));
        row.addView(clear,p.dp(46),p.dp(46));
        body.addView(row,FULL,AUTO);
        TextView hint=p.line("",13,SUB,false);
        hint.setPadding(0,p.dp(8),0,p.dp(8));
        body.addView(hint,FULL,AUTO);
        p.rule(body);
        List<Sources.Item> matches=new ArrayList<>();
        BaseAdapter adapter=new BaseAdapter() {
            @Override public int getCount() { return matches.size(); }
            @Override public Sources.Item getItem(int i) { return matches.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i,View recycled,ViewGroup parent) {
                ItemView item=recycled==null?new ItemView(p):(ItemView)recycled;
                if(recycled==null) item.addView(new Glyph(p,"next",SUB,18),p.dp(24),p.dp(24));
                Sources.Item source=getItem(i);
                String host=Uri.parse(source.url).getHost();
                String group=source.group;
                if(host!=null) group=group.isEmpty()?host:group+"  ·  "+host;
                item.bind(source.name,group,"",GREEN);
                return item;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent,view,i,id)->{
            target=matches.get(i);
            show(Step.CONFIRM);
        });
        p.add(body,list,FULL,0,1);
        Runnable filter=()->{
            String key=query.trim().toLowerCase(Locale.ROOT);
            matches.clear();
            for(Sources.Item source:sources) if(key.isEmpty() || source.name.toLowerCase(Locale.ROOT).contains(key)
                    || source.group.toLowerCase(Locale.ROOT).contains(key)) matches.add(source);
            hint.setText(matches.isEmpty()?"未找到匹配的书源":"已选 "+batch.books.size()+" 本  ·  请选择目标书源");
            adapter.notifyDataSetChanged();
        };
        filter.run();
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(Editable s) {
                query=s.toString();
                clear.setVisibility(query.isEmpty()?View.GONE:View.VISIBLE);
                filter.run();
            }
        });
    }

    private void books(Page p,LinearLayout body) {
        // Keep the action reachable even with large fonts and little vertical space.
        LinearLayout info=p.column();
        boolean compact=target.name.length()>24 || target.name.indexOf('\n')>=0 ||
                p.getResources().getDisplayMetrics().heightPixels < p.dp(410)*p.getResources().getConfiguration().fontScale;
        info.addView(p.label("目标书源  ·  "+target.name,16,GREEN,true));
        p.gap(info,6);
        if(step==Step.CONFIRM) {
            info.addView(p.label("共 "+batch.books.size()+" 本。仅更换同名同作者且能确认阅读位置的在线书，其余保留原版。",13,SUB,false));
        } else {
            progress=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
            progress.setProgressTintList(ColorStateList.valueOf(GREEN));
            progress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
            progress.setMax(batch.books.size());
            info.addView(progress,FULL,p.dp(7));
            summary=p.label("",13,SUB,false);
            info.addView(summary,FULL,AUTO);
        }
        p.gap(info,8);
        p.rule(info);
        if(compact) list.addHeaderView(info,null,false);
        else body.addView(info,FULL,AUTO);
        bookRows=new BooksAdapter(p);
        list.setAdapter(bookRows);
        p.add(body,list,FULL,0,1);
        String retry=updateRows();
        p.gap(body,8);
        if(step==Step.CONFIRM) body.addView(p.button("开始换源",true,()->start(false)),FULL,AUTO);
        else if(step==Step.RUNNING) {
            stop=p.button(stopping?"正在完成本书…":"本书后停止",false,this::stop);
            stop.setEnabled(!stopping);
            body.addView(stop,FULL,AUTO);
        } else {
            LinearLayout actions=p.row();
            if(retry!=null) {
                p.add(actions,p.button(retry,false,()->start(true)),0,AUTO,1.25f);
                p.gap(actions,8);
            }
            p.add(actions,p.button("完成",true,this::close),0,AUTO,1);
            body.addView(actions,FULL,AUTO);
        }
    }

    private String updateRows() {
        bookRows.rows=batch.rows();
        bookRows.notifyDataSetChanged();
        if(summary==null) return null;
        int done=0,skipped=0,failed=0,waiting=0;
        boolean retry=false;
        String now="";
        for(BatchSwitch.Row row:bookRows.rows) {
            if(row.done()) done++;
            else switch(row.status()) {
                case "skipped" -> skipped++;
                case "failed" -> failed++;
                case "stopped" -> waiting++;
                case "running" -> now=row.book().title;
            }
            retry|=row.retryable();
        }
        int processed=done+skipped+failed;
        progress.setProgress(processed);
        if(step==Step.RUNNING) {
            summary.setSingleLine();
            summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
            summary.setText("已处理 "+processed+" / "+bookRows.rows.size()+" 本"+(now.isEmpty()?"":"  ·  "+now));
        } else {
            summary.setText("已更换 "+done+"  ·  跳过 "+skipped+"  ·  失败 "+failed+
                    (waiting==0?"":"  ·  未处理 "+waiting));
        }
        return !retry?null:waiting>0?"重试未完成":"重试失败项";
    }

    private static final class ItemView extends LinearLayout {
        final TextView title,detail,badge;
        ItemView(Page p) {
            super(p);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(p.dp(56));
            setPadding(0,p.dp(9),0,p.dp(9));
            LinearLayout text=p.column();
            title=p.line("",16,INK,true);
            detail=p.label("",13,SUB,false);
            detail.setPadding(0,p.dp(3),0,0);
            text.addView(title);
            text.addView(detail);
            p.add(this,text,0,AUTO,1);
            p.gap(this,8);
            badge=p.line("",14,GREEN,true);
            addView(badge,AUTO,AUTO);
        }
        void bind(String name,String sub,String state,int color) {
            title.setText(name);
            detail.setVisibility(sub.isEmpty()?GONE:VISIBLE);
            detail.setText(sub);
            badge.setText(state);
            badge.setTextColor(color);
        }
    }

    private static final class BooksAdapter extends BaseAdapter {
        final Page page;
        List<BatchSwitch.Row> rows=java.util.Collections.emptyList();
        BooksAdapter(Page page) { this.page=page; }
        @Override public int getCount() { return rows.size(); }
        @Override public BatchSwitch.Row getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public boolean isEnabled(int i) { return false; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public View getView(int i,View recycled,ViewGroup parent) {
            ItemView item=recycled==null?new ItemView(page):(ItemView)recycled;
            BatchSwitch.Row row=getItem(i);
            Book b=row.book();
            String state=switch(row.status()) {
                case "running" -> "处理中";
                case "switched","unread" -> "已更换";
                case "skipped" -> "已跳过";
                case "failed" -> "失败";
                case "stopped" -> "未处理";
                default -> "待处理";
            };
            String detail=row.message();
            if(detail==null || detail.isEmpty()) {
                String from=b.online!=null?b.online.sourceName:b.id.startsWith("cloud://")?"云端在线书":"本地书籍";
                detail=b.author.isEmpty()?from:b.author+"  ·  "+from;
            }
            int color=row.done() || row.status().equals("running")?GREEN:row.retryable()?0xffa34918:SUB;
            item.bind(b.title,detail,state,color);
            return item;
        }
    }
}
