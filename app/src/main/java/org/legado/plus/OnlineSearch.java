// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.legado.plus.Sources.Item;

import static org.legado.plus.Page.*;

/** Search terms and rule responses live only in this screen, never in the activity Bundle. */
final class OnlineSearch {
    private static final int BATCH=6, MAX_HITS=1000;
    private static final ThreadPoolExecutor IO=new ThreadPoolExecutor(3,3,30,TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    static { IO.allowCoreThreadTimeOut(true); }
    private static final Handler MAIN=new Handler(Looper.getMainLooper());

    private enum Action { ADD, READ, DOWNLOAD }
    private interface Job<T> { T run() throws IOException; }

    // Retain only the application, data and running work across rotation. Results
    // are delivered on the main thread and may only navigate from a resumed screen.
    private static final class Session {
        final Context app;
        final String account;
        OnlineSearch view;
        int generation;
        final List<Future<?>> tasks=new ArrayList<>();
        List<Item> sources;
        Item scope;
        String query="",term="",error="";
        int first,offset,detailFirst,detailTop;
        final List<JSONObject> hits=new ArrayList<>();
        final Set<String> seen=new HashSet<>();
        final Map<Item,Integer> pending=new LinkedHashMap<>(),failed=new LinkedHashMap<>();
        final Map<Item,String> errors=new LinkedHashMap<>();
        int remaining;
        JSONObject selected,info;
        JSONArray chapters;
        boolean expanded,added,adding;
        Books.Book open;
        boolean download;
        int chapter;

        Session(Context context) {
            app=context.getApplicationContext();
            account=DavAccount.get(app).id;
        }
        boolean current() { return account.equals(DavAccount.get(app).id); }
        void draw() { if(view!=null) view.render(); }
        void cancel() {
            generation++;
            for(Future<?> task:tasks) task.cancel(true);
            tasks.clear();
            remaining=0;
        }
        <T> void run(Job<T> job,Consumer<T> done,Consumer<String> fail) {
            int token=generation;
            tasks.add(IO.submit(()->{
                try {
                    T result=job.run();
                    MAIN.post(()->{ if(token==generation && current()) done.accept(result); });
                } catch(Exception e) {
                    String message=(e instanceof Dav.Problem || e instanceof Online.Problem)?e.getMessage():"请求未完成，请检查网络和书源规则后重试。";
                    MAIN.post(()->{ if(token==generation && current()) fail.accept(message); });
                }
            }));
        }
        void load() {
            cancel();
            error="";
            draw();
            run(()->new Online(app).enabled(),rows->{
                sources=rows;
                draw();
            },this::fail);
        }
        void fail(String message) {
            adding=false;
            error=message;
            draw();
        }
        void clear() {
            cancel();
            term=error="";
            first=offset=0;
            hits.clear();
            seen.clear();
            pending.clear();
            failed.clear();
            errors.clear();
        }
        void search(String text) {
            clear();
            term=query=text;
            if(scope==null) for(Item item:sources) pending.put(item,1);
            else pending.put(scope,1);
            more(false);
        }
        void more(boolean retry) {
            cancel();
            error="";
            // A retry must not query additional sources or fetch unrelated pages.
            Map<Item,Integer> queue=retry?failed:pending;
            Map<Item,Integer> batch=new LinkedHashMap<>();
            for(Map.Entry<Item,Integer> row:queue.entrySet()) {
                batch.put(row.getKey(),row.getValue());
                if(batch.size()==BATCH) break;
            }
            if(retry) for(Item item:batch.keySet()) {
                pending.put(item,failed.remove(item));
                errors.remove(item);
            }
            remaining=batch.size();
            draw();
            String keyword=term;
            run(()->new Online(app),online->{
                for(Map.Entry<Item,Integer> row:batch.entrySet()) {
                    Item item=row.getKey();
                    int page=row.getValue();
                    run(()->online.search(item.url,keyword,page),
                            result->finish(item,page,result,null),message->finish(item,page,null,message));
                }
            },message->{ remaining=0; fail(message); });
        }
        void finish(Item source,int page,JSONObject result,String message) {
            remaining--;
            pending.remove(source);
            if(result==null) {
                failed.put(source,page);
                errors.put(source,message);
            } else {
                JSONArray items=result.optJSONArray("items");
                int before=hits.size();
                if(items!=null) for(int i=0;i<items.length() && hits.size()<MAX_HITS;i++) {
                    JSONObject row=items.optJSONObject(i);
                    if(row!=null && seen.add(source.url+"\n"+row.optString("bookUrl"))) hits.add(row);
                }
                if(hits.size()>before && result.optBoolean("hasMore")) pending.put(source,page+1);
            }
            if(view!=null) view.updateResults();
        }
        void detail(JSONObject hit) {
            selected=hit;
            detailFirst=detailTop=0;
            expanded=added=false;
            loadDetail();
        }
        void loadDetail() {
            cancel();
            error="";
            draw();
            JSONObject hit=selected;
            run(()->new Online(app),online->{
                if(info!=null) loadToc(online,info);
                else run(()->online.info(hit),book->{ info=book; draw(); loadToc(online,book); },this::fail);
            },this::fail);
        }
        void loadToc(Online online,JSONObject book) {
            run(()->online.contains(book),inShelf->{
                added=inShelf;
                run(()->online.toc(book),rows->{
                    if(rows.length()==0) { fail("目录中没有可读章节。"); return; }
                    chapters=rows;
                    draw();
                },this::fail);
            },this::fail);
        }
        void save(Action action,int index) {
            if(adding || chapters==null) return;
            cancel();
            adding=true;
            error="";
            draw();
            JSONObject book=info;
            JSONArray toc=chapters;
            run(()->{
                // Use the current local position and avoid rewriting an unchanged
                // catalogue (or starting a shelf sync) just to display a range.
                if(action==Action.DOWNLOAD) {
                    String id="cloud://"+Wire.bindingId(book.optString("source"),book.optString("bookUrl"));
                    Books.Book item=new Books(app).local(id);
                    if(item!=null && item.online!=null && item.online.catalog.equals(Wire.digest(toc.toString())))
                        return item;
                }
                return new Online(app).add(book,toc);
            },stored->{
                adding=false;
                added=true;
                if(action!=Action.ADD) { open=stored; chapter=index; download=action==Action.DOWNLOAD; }
                draw();
            },this::fail);
        }
    }

    private final HomeActivity p;
    private final LinearLayout screen;
    private final int pad;
    private Session state;
    private EditText input;
    private ListView list;
    private LinearLayout feedback;
    private TextView status,stop;
    private ProgressBar busy;
    private BaseAdapter results;
    private AlertDialog picker;

    OnlineSearch(HomeActivity page,boolean restore) {
        p=page;
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:20);
        Object retained=restore?p.getLastNonConfigurationInstance():null;
        if(retained instanceof Session && ((Session)retained).current()) state=(Session)retained;
        else state=new Session(p);
        screen=p.column();
        screen.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=30) screen.setOnApplyWindowInsetsListener((v,insets)->{
            int ime=insets.getInsets(WindowInsets.Type.ime()).bottom;
            int nav=insets.getInsets(WindowInsets.Type.systemBars()).bottom;
            v.setPadding(0,0,0,Math.max(0,ime-nav));
            return insets;
        });
    }

    void show(LinearLayout root) {
        if(!state.current()) {
            close();
            state=new Session(p);
        }
        if(state.view==this) {
            // A background sync may have brought in the first enabled source.
            if(state.sources!=null && state.sources.isEmpty()) {
                state.sources=null;
                state.load();
            }
            return;
        }
        state.view=this;
        root.removeAllViews();
        root.addView(screen,FULL,FULL);
        if(state.sources==null && state.tasks.isEmpty()) state.load();
        else render();
    }

    private void remember() {
        if(input!=null) state.query=input.getText().toString();
        if(list==null || list.getChildCount()==0) return;
        int first=list.getFirstVisiblePosition(),offset=list.getChildAt(0).getTop();
        if(state.selected==null) { state.first=first; state.offset=offset; }
        else { state.detailFirst=first; state.detailTop=offset; }
    }
    void pause() {
        if(picker!=null) picker.dismiss();
        remember();
        state.view=null;
    }
    Object retain() { return state; }
    void close() {
        if(picker!=null) picker.dismiss();
        state.view=null;
        state.cancel();
        p.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(screen.getWindowToken(),0);
    }
    boolean back() {
        if(state.adding) return true;
        if(state.selected==null) { close(); return false; }
        state.cancel();
        state.error="";
        state.selected=state.info=null;
        state.chapters=null;
        render();
        return true;
    }
    private LinearLayout top(String title,String back) {
        LinearLayout row=p.row();
        row.setPadding(pad-p.dp(10),0,pad,0);
        row.setMinimumHeight(p.dp(56));
        p.tool(row,"back",back,p::onBackPressed);
        p.add(row,p.line(title,21,INK,true),0,AUTO,1);
        screen.addView(row,FULL,AUTO);
        return row;
    }

    private TextView link(String title,Runnable action) {
        TextView text=p.line(title,14,GREEN,true);
        text.setMinHeight(p.dp(46));
        text.setGravity(Gravity.CENTER);
        p.action(text,null,action);
        return text;
    }
    private LinearLayout inset() {
        LinearLayout box=p.column();
        box.setPadding(pad,0,pad,0);
        return box;
    }
    private TextView limited(String text,float size,int color,int lines,boolean bold) {
        TextView label=p.label(text,size,color,bold);
        label.setMaxLines(lines);
        label.setEllipsize(TextUtils.TruncateAt.END);
        return label;
    }
    private View art(JSONObject row,int width) {
        FrameLayout tile=new FrameLayout(p);
        tile.setBackground(p.fill(WHITE,4));
        tile.setClipToOutline(true);
        tile.setElevation(p.dp(1));
        tile.setLayoutParams(new LinearLayout.LayoutParams(p.dp(width),p.dp(width*1.44f)));
        tile.addView(new Art(p,-1,row.optString("name")),new FrameLayout.LayoutParams(-1,-1));
        if(!row.optString("coverUrl").isEmpty())
            CloudCovers.layer(p,tile,image->OnlineCovers.bind(image,row));
        return tile;
    }
    private void render() {
        input=null;
        list=null;
        screen.removeAllViews();
        screen.setFocusableInTouchMode(true);
        screen.requestFocus();
        busy=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
        busy.setIndeterminate(true);
        busy.setVisibility(View.INVISIBLE);
        screen.addView(busy,FULL,p.dp(3));
        if(state.selected==null) search();
        else details();
        if(state.open!=null) {
            Books.Book book=state.open;
            state.open=null;
            if(state.download) p.downloads(book);
            else p.openOnline(book,state.chapter);
        }
    }

    private void search() {
        LinearLayout bar=top("在线搜书","返回发现");
        if(state.sources==null || state.sources.isEmpty()) {
            LinearLayout box=inset();
            p.gap(box,24);
            if(state.sources==null) {
                if(state.error.isEmpty()) {
                    box.addView(p.label("正在读取书源…",15,SUB,false));
                    busy.setVisibility(View.VISIBLE);
                } else {
                    box.addView(p.label(state.error,15,INK,false));
                    p.gap(box,16);
                    box.addView(p.button("重试",true,state::load));
                }
            } else {
                LinearLayout card=p.column();
                card.setBackground(p.fill(SOFT,20));
                card.setPadding(pad,p.dp(22),pad,p.dp(22));
                card.addView(new Glyph(p,"search",GREEN,28),p.dp(30),p.dp(34));
                p.gap(card,14);
                card.addView(p.label("还没有启用的书源",21,INK,true));
                p.gap(card,8);
                card.addView(p.label("请先导入书源，或在书源管理中打开已有书源的开关。",15,SUB,false));
                p.gap(card,22);
                card.addView(p.button("书源管理",true,p::manageSearchSources));
                box.addView(card);
            }
            ScrollView scroll=new ScrollView(p);
            scroll.addView(box,FULL,AUTO);
            p.add(screen,scroll,FULL,0,1);
            return;
        }
        bar.addView(link("书源管理",p::manageSearchSources));
        LinearLayout form=inset();
        LinearLayout row=p.row(),field=p.row();
        field.setBackground(p.fill(SOFT,14));
        field.setPadding(p.dp(12),0,p.dp(6),0);
        field.addView(new Glyph(p,"search",SUB,18),p.dp(18),p.dp(46));
        input=new EditText(p);
        input.setSingleLine();
        input.setTextSize(16);
        input.setBackground(null);
        input.setPadding(p.dp(9),0,0,0);
        input.setTextColor(INK);
        input.setHintTextColor(SUB);
        input.setHint("书名或作者");
        input.setContentDescription("书名或作者");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setText(state.query);
        input.setSelection(input.length());
        input.setOnEditorActionListener((v,action,key)->{
            if(key==null || key.getAction()==KeyEvent.ACTION_DOWN) submit();
            return true;
        });
        p.add(field,input,0,p.dp(48),1);
        p.add(row,field,0,AUTO,1);
        p.gap(row,9);
        TextView submit=p.button("搜索",true,this::submit);
        submit.setMinWidth(p.dp(68));
        row.addView(submit);
        form.addView(row);
        LinearLayout scope=p.row();
        scope.addView(new Glyph(p,"tune",GREEN,16),p.dp(20),p.dp(48));
        p.gap(scope,6);
        String selected=state.scope==null?"全部书源":state.scope.name;
        TextView source=p.line(selected,14,GREEN,true);
        source.setMaxWidth(p.dp(Math.max(90,p.getResources().getConfiguration().screenWidthDp/3)));
        scope.addView(source);
        p.action(scope,selected,this::choose);
        LinearLayout summary=p.row();
        summary.addView(scope);
        p.gap(summary,8);
        status=p.line("",13,SUB,false);
        status.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        p.add(summary,status,0,AUTO,1);
        stop=link("停止",()->{
            state.cancel();
            updateResults();
        });
        stop.setMinWidth(p.dp(46));
        summary.addView(stop);
        form.addView(summary);
        screen.addView(form,FULL,AUTO);
        p.rule(screen);
        list=new ListView(p);
        list.setDivider(null);
        feedback=inset();
        list.addFooterView(feedback,null,false);
        results=new BaseAdapter() {
            public int getCount() { return state.hits.size(); }
            public JSONObject getItem(int i) { return state.hits.get(i); }
            public long getItemId(int i) { return i; }
            public View getView(int pos,View recycled,ViewGroup parent) {
                JSONObject hit=getItem(pos);
                if(recycled!=null && recycled.getTag()==hit) return recycled;
                LinearLayout item=inset();
                item.setTag(hit);
                LinearLayout body=p.row();
                body.setPadding(0,p.dp(14),0,p.dp(14));
                body.addView(art(hit,54));
                p.gap(body,15);
                LinearLayout col=p.column();
                col.addView(limited(hit.optString("name"),17,INK,2,true));
                String byline=join(hit,"author","kind");
                if(!byline.isEmpty()) {
                    p.gap(col,5);
                    col.addView(p.line(byline,14,SUB,false));
                }
                p.gap(col,5);
                col.addView(p.line(join(hit,"sourceName","lastChapter"),13,GREEN,false));
                p.add(body,col,0,AUTO,1);
                body.addView(new Glyph(p,"next",SUB,15),p.dp(20),p.dp(40));
                item.addView(body);
                p.rule(item);
                return item;
            }
        };
        list.setAdapter(results);
        list.setOnItemClickListener((adapter,v,pos,id)->{
            if(pos>=state.hits.size()) return;
            remember();
            hide();
            state.detail(state.hits.get(pos));
        });
        p.add(screen,list,FULL,0,1);
        updateResults();
        list.setSelectionFromTop(state.first,state.offset);
    }

    private static String join(JSONObject row,String... keys) {
        StringBuilder result=new StringBuilder();
        for(String key:keys) {
            if(row.isNull(key)) continue;
            String value=row.optString(key).trim();
            if(value.isEmpty()) continue;
            if(result.length()>0) result.append("  ·  ");
            result.append(value);
        }
        return result.toString();
    }
    private void hide() {
        p.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(screen.getWindowToken(),0);
    }
    private void submit() {
        String keyword=input.getText().toString().trim();
        if(keyword.isEmpty()) {
            input.requestFocus();
            input.setError("请输入书名或作者");
            return;
        }
        hide();
        state.search(keyword);
    }
    private void choose() {
        hide();
        String[] labels=new String[state.sources.size()+1];
        labels[0]="全部书源";
        int selected=0;
        for(int i=1;i<labels.length;i++) {
            Item item=state.sources.get(i-1);
            labels[i]=item.name;
            if(item==state.scope) selected=i;
        }
        picker=new AlertDialog.Builder(p).setTitle("选择书源")
                .setSingleChoiceItems(labels,selected,(d,index)->{
                    d.dismiss();
                    Item item=index==0?null:state.sources.get(index-1);
                    if(item==state.scope) return;
                    remember();
                    state.clear();
                    state.scope=item;
                    render();
                }).setNegativeButton("取消",null).show();
        picker.setOnDismissListener(d->picker=null);
    }

    private void updateResults() {
        int count=state.hits.size();
        boolean searching=state.remaining>0;
        stop.setVisibility(searching?View.VISIBLE:View.GONE);
        busy.setVisibility(searching?View.VISIBLE:View.INVISIBLE);
        status.setText(state.term.isEmpty()?(state.scope==null?state.sources.size()+" 个可用书源":"仅搜此书源"):
                (searching?"搜索中 · ":"")+"找到 "+count+" 本");
        feedback.removeAllViews();
        p.gap(feedback,16);
        if(state.term.isEmpty()) {
            feedback.addView(p.label("输入书名或作者，搜索已启用的书源。",15,INK,true));
            p.gap(feedback,8);
            String note=state.scope==null?"搜索时会把关键词发送给所选书源。可点「全部书源」改用单个书源。":"本次搜索只向选中的书源发送关键词。";
            if(state.scope==null && state.sources.size()>BATCH) note+="每次最多搜索 "+BATCH+" 个书源。";
            feedback.addView(p.label(note,14,SUB,false));
        } else if(!searching) {
            if(!state.error.isEmpty()) feedback.addView(p.label(state.error,14,SUB,false));
            if(count==0 && state.error.isEmpty() && state.failed.isEmpty() && state.pending.isEmpty()) {
                feedback.addView(p.label("没有找到相关书籍",18,INK,true));
                p.gap(feedback,8);
                feedback.addView(p.label("试试更短的关键词，或切换书源。",14,SUB,false));
            }
            if(!state.failed.isEmpty() && count<MAX_HITS) {
                Item example=state.failed.keySet().iterator().next();
                String message=state.failed.size()==1?example.name+" · "+state.errors.get(example):
                        state.failed.size()+" 个书源未完成搜索";
                feedback.addView(limited(message,14,SUB,3,false));
                feedback.addView(link("重试",()->more(true)),FULL,AUTO);
            }
            if(count>=MAX_HITS) {
                feedback.addView(p.label("结果较多，请缩小搜索范围。",14,SUB,false));
            } else if(!state.pending.isEmpty()) {
                String title=state.pending.containsValue(1)?"继续搜索":"下一页";
                feedback.addView(p.button(title,false,()->more(false)),FULL,AUTO);
            }
        }
        p.gap(feedback,18);
        results.notifyDataSetChanged();
    }
    private void more(boolean failed) {
        remember();
        hide();
        state.more(failed);
    }

    private void details() {
        top("图书详情","返回搜索结果");
        JSONObject row=state.info==null?state.selected:state.info;
        LinearLayout header=inset();
        p.gap(header,12);
        LinearLayout summary=p.row();
        summary.addView(art(row,82));
        p.gap(summary,16);
        LinearLayout caption=p.column();
        caption.addView(limited(row.optString("name"),21,INK,3,true));
        String byline=join(row,"author","kind");
        if(!byline.isEmpty()) {
            p.gap(caption,7);
            caption.addView(limited(byline,14,SUB,2,false));
        }
        p.gap(caption,8);
        TextView tag=p.line(row.optString("sourceName",state.selected.optString("sourceName")),13,GREEN,true);
        tag.setBackground(p.fill(SOFT,8));
        tag.setPadding(p.dp(9),p.dp(5),p.dp(9),p.dp(5));
        caption.addView(tag,AUTO,AUTO);
        p.add(summary,caption,0,AUTO,1);
        header.addView(summary);
        String intro=join(row,"intro");
        if(!intro.isEmpty()) {
            p.gap(header,18);
            TextView about=limited(intro,15,INK,state.expanded?Integer.MAX_VALUE:4,false);
            about.setLineSpacing(p.dp(4),1);
            header.addView(about);
            TextView expand=link(state.expanded?"收起简介":"展开简介",()->{
                state.expanded=!state.expanded;
                state.detailFirst=state.detailTop=0;
                render();
            });
            header.addView(expand,AUTO,AUTO);
            if(!state.expanded) {
                expand.setVisibility(View.GONE);
                about.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                    android.text.Layout lines=about.getLayout();
                    if(lines!=null && lines.getLineCount()>0)
                        expand.setVisibility(lines.getEllipsisCount(lines.getLineCount()-1)>0?View.VISIBLE:View.GONE);
                });
            }
        }
        p.gap(header,20);
        p.rule(header);
        LinearLayout title=p.row();
        title.setMinimumHeight(p.dp(52));
        title.addView(p.line("目录",18,INK,true));
        p.gap(title,12);
        int count=state.chapters==null?0:state.chapters.length();
        TextView size=p.line(count==0?"":"共 "+count+" 章",13,SUB,false);
        size.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        p.add(title,size,0,AUTO,1);
        header.addView(title);
        String last=join(row,"lastChapter");
        if(!last.isEmpty()) {
            header.addView(p.line("最新 · "+last,14,SUB,false));
            p.gap(header,9);
        }
        if(!state.error.isEmpty() && count==0) {
            header.addView(p.label(state.error,14,SUB,false));
            header.addView(link("重试",state::loadDetail),FULL,AUTO);
        } else if(count==0) {
            header.addView(p.label(state.info==null?"正在读取详情…":"正在读取目录…",14,SUB,false));
            busy.setVisibility(View.VISIBLE);
        }
        list=new ListView(p);
        list.setDivider(null);
        list.addHeaderView(header,null,false);
        JSONArray rows=state.chapters;
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return count; }
            public JSONObject getItem(int i) { return rows.optJSONObject(i); }
            public long getItemId(int i) { return i; }
            public boolean isEnabled(int i) { return !state.adding; }
            public boolean areAllItemsEnabled() { return false; }
            public View getView(int pos,View recycled,ViewGroup parent) {
                LinearLayout line;
                if(recycled==null) {
                    line=p.row();
                    line.setPadding(pad,p.dp(10),pad,p.dp(10));
                    line.setMinimumHeight(p.dp(52));
                    LinearLayout labels=new LinearLayout(p);
                    labels.setOrientation(LinearLayout.VERTICAL);
                    labels.addView(limited("",13,GREEN,2,true));
                    labels.addView(limited("",15,INK,2,false));
                    p.add(line,labels,0,AUTO,1);
                    line.addView(p.line("付费",12,SUB,false));
                } else line=(LinearLayout)recycled;
                JSONObject chapter=getItem(pos);
                LinearLayout labels=(LinearLayout)line.getChildAt(0);
                TextView group=(TextView)labels.getChildAt(0);
                group.setText(chapter.optString("volume"));
                group.setVisibility(group.length()==0?View.GONE:View.VISIBLE);
                ((TextView)labels.getChildAt(1)).setText(chapter.optString("name"));
                line.getChildAt(1).setVisibility(chapter.optBoolean("isVip") || chapter.optBoolean("isPay")?
                        View.VISIBLE:View.GONE);
                return line;
            }
        });
        list.setOnItemClickListener((a,v,index,id)->{
            if(index>0 && index<=count) {
                remember();
                state.save(Action.READ,index-1);
            }
        });
        p.add(screen,list,FULL,0,1);
        list.setSelectionFromTop(state.detailFirst,state.detailTop);
        if(count==0) return;
        p.rule(screen);
        if(!state.error.isEmpty()) {
            TextView error=limited(state.error,14,SUB,2,false);
            error.setPadding(pad,p.dp(6),pad,0);
            screen.addView(error);
        }
        LinearLayout buttons=p.row();
        buttons.setPadding(pad,p.dp(10),pad,p.dp(12));
        TextView add=p.button(state.added?"离线下载":"加入书架",false,()->{
            remember();
            state.save(state.added?Action.DOWNLOAD:Action.ADD,-1);
        });
        add.setEnabled(!state.adding);
        p.add(buttons,add,0,AUTO,1);
        p.gap(buttons,12);
        TextView read=p.button(state.added?"继续阅读":"开始阅读",true,()->{
            remember();
            state.save(Action.READ,-1);
        });
        read.setEnabled(!state.adding);
        p.add(buttons,read,0,AUTO,1.3f);
        screen.addView(buttons,FULL,AUTO);
        if(state.adding) busy.setVisibility(View.VISIBLE);
    }
}
