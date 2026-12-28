// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.legado.plus.Books.Book;
import static org.legado.plus.Page.*;

/** Retain only the pending choice and requests across rotation, never the old window. */
@SuppressWarnings("deprecation")
public final class SwitchPanel extends Fragment {
    private static final String TAG="switch-source";
    private enum Step { SOURCES, RESULTS, REVIEW, CHAPTERS }
    private record Menu(SourceSwitch engine,List<Sources.Item> sources,List<JSONObject> local) {}
    private final Handler main=new Handler(Looper.getMainLooper());
    private Book book,ready;
    private Context app;
    private String account;
    private Menu menu;
    private Sources.Item source;
    private List<JSONObject> hits;
    private JSONObject hit;
    private SourceSwitch.Plan plan;
    private Step step=Step.SOURCES;
    private int selected=-1,version;
    private boolean manual,applying,closed;
    private Dialog dialog;
    private Thread worker;
    private String busy,error;
    private Runnable retry;
    private final SharedPreferences.OnSharedPreferenceChangeListener watch=(prefs,key)->{
        if(!account.equals(DavAccount.get(app).id)) close();
    };

    static void open(HomeActivity page,Book book) {
        FragmentManager fm=page.getFragmentManager();
        if(page.isFinishing() || page.isDestroyed() || fm.isStateSaved() ||
                book.online==null || fm.findFragmentByTag(TAG)!=null) return;
        SwitchPanel panel=new SwitchPanel();
        panel.book=book;
        panel.account=DavAccount.get(page).id;
        fm.beginTransaction().add(panel,TAG).commit();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setRetainInstance(true);
        app=getActivity().getApplicationContext();
        // Never replay a confirmation after process death.
        if(book==null || !account.equals(DavAccount.get(app).id)) return;
        DavAccount.prefs(app).registerOnSharedPreferenceChangeListener(watch);
        load();
    }
    @Override public void onResume() { super.onResume(); render(); }
    @Override public void onPause() { detachViews(); super.onPause(); }
    @Override public void onDestroy() { dispose(); super.onDestroy(); }
    private void detachViews() {
        if(dialog!=null) dialog.dismiss();
        dialog=null;
    }
    private void dispose() {
        if(closed) return;
        closed=true;
        DavAccount.prefs(app).unregisterOnSharedPreferenceChangeListener(watch);
        detachViews();
        if(worker!=null) worker.interrupt();
        worker=null;
    }
    private void close() {
        if(closed) return;
        dispose();
        FragmentManager fm=getFragmentManager();
        if(fm!=null && !fm.isDestroyed()) fm.beginTransaction().remove(this).commitAllowingStateLoss();
    }
    private void back() {
        if(applying) return;
        if(worker!=null && menu!=null) {
            worker.interrupt();
            worker=null;
        } else if(error!=null && menu!=null) {
            error=null;
        } else if(step==Step.CHAPTERS) step=Step.REVIEW;
        else if(step==Step.REVIEW && hits!=null) step=Step.RESULTS;
        else if(step!=Step.SOURCES) {
            hits=null;
            step=Step.SOURCES;
        } else { close(); return; }
        render();
    }

    private <T> void run(String label,Callable<T> request,Consumer<T> next,Runnable again) {
        if(closed || worker!=null) return;
        error=null;
        busy=label;
        retry=again;
        worker=new Thread(()->{
            Thread owner=Thread.currentThread();
            try {
                T value=request.call();
                main.post(()->{
                    if(worker!=owner) return;
                    worker=null;
                    applying=false;
                    next.accept(value);
                    render();
                });
            } catch(Exception e) {
                String message=e instanceof Online.Problem ? e.getMessage() : "请求未完成，请检查网络和书源后重试";
                main.post(()->{
                    if(worker!=owner) return;
                    worker=null;
                    applying=false;
                    error=message;
                    render();
                });
            }
        },"switch-source");
        worker.start();
        render();
    }
    private void load() {
        run("正在读取书源",()->{
            SourceSwitch engine=new SourceSwitch(app,book);
            return new Menu(engine,engine.enabled(),engine.linked());
        },value->menu=value,this::load);
    }
    private void search(Sources.Item item) {
        source=item;
        run("正在搜索「"+item.name+"」",()->menu.engine.search(item.url),rows->{
            hits=rows;
            step=Step.RESULTS;
        },()->search(item));
    }
    private void prepare(JSONObject item) {
        run("正在核对章节",()->menu.engine.prepare(item),value->{
            hit=item;
            plan=value;
            selected=value.suggested;
            manual=false;
            step=Step.REVIEW;
        },()->prepare(item));
    }
    private void apply() {
        int index=selected;
        boolean picked=manual;
        applying=true;
        run("正在更换书源",()->menu.engine.apply(plan,index,picked),value->ready=value,this::apply);
    }

    private void render() {
        if(closed || !isResumed()) return;
        HomeActivity p=(HomeActivity)getActivity();
        if(p==null || p.isFinishing() || p.isDestroyed()) return;
        if(book==null || !account.equals(DavAccount.get(app).id)) { close(); return; }
        if(ready!=null) {
            close();
            p.openOnline(ready,-1);
            return;
        }
        detachViews();
        dialog=new Dialog(p,android.R.style.Theme_Material_Light_Dialog_NoActionBar);
        dialog.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        dialog.setCanceledOnTouchOutside(false);
        dialog.setCancelable(!applying);
        dialog.setOnCancelListener(d->{ if(dialog==d) back(); });
        LinearLayout body=p.column(),head=p.row();
        int screenWidth=p.getResources().getDisplayMetrics().widthPixels;
        int screenHeight=p.getResources().getDisplayMetrics().heightPixels;
        boolean wide=step==Step.REVIEW && worker==null && screenWidth>screenHeight && screenWidth>=p.dp(500);
        int pad=p.dp(16);
        body.setPadding(pad,p.dp(wide?4:8),pad,wide?p.dp(10):pad);
        dialog.setContentView(body);
        String title=switch(step) {
            case SOURCES -> "更换书源";
            case RESULTS -> "选择版本";
            case REVIEW -> "核对阅读位置";
            case CHAPTERS -> "手选章节";
        };
        if(!applying && menu!=null && (worker!=null || step!=Step.SOURCES || error!=null))
            p.tool(head,"back","返回",this::back);
        if(wide) {
            head.addView(p.line(title,19,INK,true),AUTO,AUTO);
            p.gap(head,16);
            String edition=book.title+(book.author.isEmpty()?"":"  ·  "+book.author);
            p.add(head,p.line(edition,14,SUB,false),0,AUTO,1);
        } else p.add(head,p.line(title,19,INK,true),0,AUTO,1);
        if(!applying) {
            TextView cancel=p.line("取消",15,GREEN,false);
            cancel.setGravity(Gravity.CENTER);
            p.action(cancel,null,this::close);
            head.addView(cancel,p.dp(50),p.dp(48));
        }
        body.addView(head,FULL,AUTO);
        boolean failed=error!=null && step!=Step.REVIEW;
        int height=AUTO;
        if(worker!=null || failed) {
            LinearLayout status=p.row();
            if(worker!=null) {
                status.addView(new ProgressBar(p),p.dp(24),p.dp(24));
                p.gap(status,12);
            }
            p.add(status,p.label(failed?error:busy,15,INK,false),0,AUTO,1);
            status.setPadding(0,p.dp(16),0,p.dp(16));
            body.addView(status,FULL,AUTO);
            if(failed) body.addView(p.button("重试",true,retry),FULL,AUTO);
        } else {
            if(step==Step.REVIEW) {
                height=Math.min(screenHeight-p.dp(76),p.dp(wide?276:452));
                review(p,body,wide);
            } else list(p,body);
        }
        int width=Math.min(screenWidth-p.dp(28),p.dp(wide?600:486));
        dialog.show();
        dialog.getWindow().setLayout(width,height);
    }

    private void review(Page p,LinearLayout body,boolean wide) {
        ScrollView scroll=new ScrollView(p);
        LinearLayout text=p.column();
        scroll.addView(text,FULL,AUTO);
        p.add(body,scroll,FULL,0,1);
        if(error!=null) {
            text.addView(p.label(error,14,INK,true));
            p.gap(text,8);
        }
        LinearLayout original=text,target=p.column();
        int pad=p.dp(wide?8:12);
        if(wide) {
            LinearLayout pair=p.row();
            original=p.column();
            original.setPadding(pad,pad,pad,pad);
            p.add(pair,original,0,AUTO,1);
            pair.addView(new Glyph(p,"next",SUB,18),p.dp(28),p.dp(28));
            p.add(pair,target,0,AUTO,1);
            text.addView(pair,FULL,AUTO);
        } else {
            text.addView(p.label(book.title,18,INK,true));
            if(!book.author.isEmpty()) text.addView(p.label(book.author,14,SUB,false));
            p.gap(text,12);
        }
        original.addView(p.label("当前章节  ·  "+origin(),13,SUB,false));
        original.addView(p.label(plan.current,16,INK,true));
        if(wide) {
            p.gap(original,4);
            original.addView(p.label((book.chapter+1)+" / "+book.count,13,SUB,false));
        } else {
            p.gap(text,10);
            text.addView(target,FULL,AUTO);
        }
        target.setPadding(pad,pad,pad,pad);
        target.setBackground(p.fill(SOFT,14));
        String name=hit.optString("sourceName")+(hits!=null?"  ·  版本 "+version:
                hit.has("cloudEdition")?"  ·  云端版本":"  ·  本机版本");
        String label=plan.cloud?"云端新进度":manual?"已选章节":"匹配章节";
        target.addView(p.label(label+"  ·  "+name,13,GREEN,false));
        if(selected<0) target.addView(p.label(plan.cloud?"无法确认云端章节，请返回重新选择":"未能唯一匹配，请手选章节",16,INK,true));
        else {
            target.addView(p.label(plan.titles.get(selected),16,INK,true));
            p.gap(target,4);
            String resume=plan.cloud?"按云端位置续读":manual?"从章首开始":"尝试续读原段落";
            target.addView(p.label((selected+1)+" / "+plan.titles.size()+"  ·  "+resume,13,GREEN,false));
        }
        p.gap(text,wide?5:10);
        text.addView(p.label("书签、笔记和缓存按版本保留。开启书架同步后，支持换源同步的设备会显示所选版本。",13,SUB,false));
        p.gap(body,wide?8:12);
        LinearLayout actions=p.row();
        body.addView(actions,FULL,AUTO);
        if(!plan.cloud) {
            p.add(actions,p.button("手选章节",selected<0,()->{
                step=Step.CHAPTERS;
                error=null;
                render();
            }),0,AUTO,1);
            if(selected>=0) p.gap(actions,8);
        }
        if(selected>=0) {
            String confirm=plan.cloud?"打开云端进度":"确认更换";
            p.add(actions,p.button(error==null?confirm:"重试",true,this::apply),0,AUTO,1);
        }
    }

    private String origin() {
        return book.online.sourceName.isEmpty()?"当前版本":book.online.sourceName;
    }
    private String edition(JSONObject item) {
        String latest=item.optString("lastChapter").trim();
        if(!latest.isEmpty()) return "最新  ·  "+latest;
        String last=Uri.parse(item.optString("bookUrl")).getLastPathSegment();
        return last==null || last.length()>60 || last.contains("?") || last.contains("#")
                ? "" : last;
    }

    private void list(Page p,LinearLayout body) {
        Step mode=step;
        int local=menu.local.size();
        boolean cloudVersion=menu.local.stream().anyMatch(item->item.has("cloudEdition"));
        int remote=local==0?0:local+1;
        int count;
        String detail;
        if(mode==Step.SOURCES) {
            count=remote+(menu.sources.isEmpty()?0:1+menu.sources.size());
            detail="当前书源  ·  "+origin();
        } else if(mode==Step.RESULTS) {
            count=hits.size();
            detail=source.name+"  ·  "+count+" 个同名同作者版本";
        } else {
            count=plan.titles.size();
            detail="当前章节  ·  "+plan.current;
        }
        body.addView(p.line(book.title+(book.author.isEmpty()?"":"  ·  "+book.author),16,INK,true));
        p.gap(body,4);
        body.addView(p.line(detail,14,SUB,false));
        p.gap(body,12);
        p.rule(body);
        if(count==0) {
            p.gap(body,16);
            body.addView(p.label(mode==Step.SOURCES?"暂无其他可用书源，请在发现页启用更多书源。":
                    "未找到同名同作者的版本，请返回选择其他书源。",15,SUB,false));
            p.gap(body,16);
            body.addView(p.button("重试",true,retry),FULL,AUTO);
            return;
        }
        ListView choices=new ListView(p);
        choices.setDivider(null);
        choices.setFastScrollEnabled(count>60);
        choices.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return count; }
            @Override public Integer getItem(int i) { return i; }
            @Override public long getItemId(int i) { return i; }
            @Override public boolean areAllItemsEnabled() { return mode!=Step.SOURCES; }
            @Override public boolean isEnabled(int i) {
                return mode!=Step.SOURCES || i!=0 && i!=remote;
            }
            @Override public int getViewTypeCount() { return 2; }
            @Override public int getItemViewType(int i) { return isEnabled(i)?1:0; }
            @Override public View getView(int i,View recycled,ViewGroup parent) {
                if(!isEnabled(i)) {
                    String name=i>=remote?"按书名搜索其他版本":cloudVersion?"已关联版本":"本机版本";
                    TextView group=p.line(name,13,GREEN,true);
                    group.setPadding(0,p.dp(12),0,p.dp(2));
                    return group;
                }
                String title,sub="",index="";
                if(mode==Step.CHAPTERS) {
                    title=plan.titles.get(i);
                    index=Integer.toString(i+1);
                } else if(mode==Step.RESULTS) {
                    JSONObject item=hits.get(i);
                    title="版本 "+(i+1);
                    sub=edition(item);
                } else if(i<remote) {
                    JSONObject item=menu.local.get(i-1);
                    title=item.optString("sourceName");
                    sub=item.has("cloudEdition")?"云端 · 联网读取目录":edition(item);
                } else {
                    Sources.Item item=menu.sources.get(i-remote-1);
                    title=item.name;
                    sub=item.group;
                }
                LinearLayout line=(LinearLayout)recycled;
                if(line==null) {
                    line=p.row();
                    line.setMinimumHeight(p.dp(52));
                    line.setPadding(p.dp(6),p.dp(8),p.dp(4),p.dp(8));
                    line.addView(p.line("",13,SUB,false));
                    LinearLayout labels=p.column();
                    labels.addView(p.line("",16,INK,true));
                    labels.addView(p.line("",13,SUB,false));
                    p.add(line,labels,0,AUTO,1);
                    line.addView(new Glyph(p,"next",SUB,18),p.dp(24),p.dp(24));
                }
                boolean active=mode==Step.CHAPTERS && i==selected;
                line.setBackground(active?p.fill(SOFT,12):null);
                ((TextView)line.getChildAt(0)).setText(index.isEmpty()?"":index+"   ");
                LinearLayout labels=(LinearLayout)line.getChildAt(1);
                ((TextView)labels.getChildAt(0)).setText(title);
                TextView extra=(TextView)labels.getChildAt(1);
                extra.setText(sub);
                extra.setVisibility(sub.isEmpty()?View.GONE:View.VISIBLE);
                return line;
            }
        });
        choices.setOnItemClickListener((parent,view,i,id)->{
            if(mode!=step || worker!=null || closed) return;
            if(mode==Step.SOURCES) {
                if(i<remote) prepare(menu.local.get(i-1));
                else search(menu.sources.get(i-remote-1));
            } else if(mode==Step.RESULTS) {
                version=i+1;
                prepare(hits.get(i));
            } else {
                selected=i;
                manual=true;
                step=Step.REVIEW;
                render();
            }
        });
        body.addView(choices,FULL,AUTO);
        if(mode==Step.CHAPTERS)
            choices.setSelection(Math.max(0,Math.min(count-1,selected<0?book.chapter:selected)-2));
    }
}
