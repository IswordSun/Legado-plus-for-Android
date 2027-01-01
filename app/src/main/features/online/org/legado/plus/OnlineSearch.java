// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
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

    private record Failure(String message,SourceSessions.LoginRequired login) {}
    private record Retry(SourceSessions.LoginRequired login,Item source,boolean introduction) {}
    // Only a detached session may wait here. Never save a query, website data,
    // an Activity or its continuation in the system state.
    private static final String LOGIN_KEY="onlineSearchLogin";
    private record Waiting(Session session,Retry retry) {}
    private static final LoginSlot<Waiting> waiting=new LoginSlot<>(LOGIN_KEY);
    private Retry retry;
    record Draft(String account,String key,String query) {}
    private record Choices(List<Item> rows,List<Item> combined,String key,Map<String,Integer> reviews) {}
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
        List<Item> sources,combined;
        Map<String,Integer> reviews=Collections.emptyMap();
        Item scope;
        String scopeKey;
        boolean needsChoice;
        SearchSourcePicker.Filter choosing;
        String query="",term="",error="";
        int first,offset,detailFirst,detailTop;
        final List<JSONObject> hits=new ArrayList<>();
        final Set<String> seen=new HashSet<>();
        final Map<Item,Integer> pending=new LinkedHashMap<>(),failed=new LinkedHashMap<>();
        final Map<Item,Failure> errors=new LinkedHashMap<>();
        SourceSessions.LoginRequired detailLogin;
        int remaining;
        JSONObject selected,info;
        JSONArray chapters;
        BitSet previews=new BitSet();
        boolean expanded,adding,loadingIntro;
        Books.Book existing,open;
        Set<String> shelf=new HashSet<>();
        Future<?> indexing;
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
            loadingIntro=false;
            if(indexing!=null) { indexing.cancel(true); indexing=null; }
            for(Future<?> task:tasks) task.cancel(true);
            tasks.clear();
            remaining=0;
        }
        <T> void run(Job<T> job,Consumer<T> done,Consumer<Failure> fail) {
            run(IO,job,done,fail);
        }
        <T> void run(ThreadPoolExecutor queue,Job<T> job,Consumer<T> done,Consumer<Failure> fail) {
            int token=generation;
            tasks.add(queue.submit(()->{
                try {
                    T result=job.run();
                    MAIN.post(()->{ if(token==generation && current()) done.accept(result); });
                } catch(Exception e) {
                    String message=(e instanceof Dav.Problem || e instanceof Online.Problem)?e.getMessage():"请求未完成，请检查网络和书源规则后重试。";
                    Failure failure=new Failure(message,e instanceof SourceSessions.LoginRequired login?login:null);
                    MAIN.post(()->{ if(token==generation && current()) fail.accept(failure); });
                }
            }));
        }
        void load() {
            cancel();
            error="";
            draw();
            String key=scopeKey;
            run(SearchScope.IO,()->{
                Online online=new Online(app);
                List<Item> rows=online.enabled();
                return new Choices(rows,online.combinedSearch(rows),
                        key==null?SearchScope.read(app,account):key,online.reviewLabels());
            },choices->{
                sources=choices.rows();
                combined=choices.combined();
                reviews=choices.reviews();
                scopeKey=choices.key();
                scope=null;
                for(Item item:sources) if(item.version.equals(scopeKey)) {
                    scope=item;
                    break;
                }
                needsChoice=scope==null && !scopeKey.isEmpty();
                draw();
            },this::fail);
        }
        void fail(Failure failure) {
            detailLogin=failure.login;
            fail(failure.message);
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
        void indexShelf() {
            if(selected!=null || term.isEmpty() || indexing!=null) return;
            int token=generation;
            indexing=IO.submit(()->{
                Set<String> ids=Online.shelfIds(app);
                MAIN.post(()->{
                    if(token!=generation || !current()) return;
                    indexing=null;
                    if(shelf.equals(ids)) return;
                    shelf=ids;
                    if(view!=null && selected==null && choosing==null) view.results.notifyDataSetChanged();
                });
            });
        }
        void search(String text) {
            if(needsChoice || !current()) return;
            clear();
            term=query=text;
            if(scope==null) {
                for(Item item:combined) pending.put(item,1);
            } else pending.put(scope,1);
            if(pending.isEmpty()) { draw(); return; }
            more(false);
        }
        void more(boolean retry) { more(retry,null); }
        void more(boolean retry,Item only) {
            cancel();
            error="";
            // A retry must not query additional sources or fetch unrelated pages.
            Map<Item,Integer> queue=retry?failed:pending;
            Map<Item,Integer> batch=new LinkedHashMap<>();
            for(Map.Entry<Item,Integer> row:queue.entrySet()) {
                if(only!=null && row.getKey()!=only) continue;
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
                // DAV can replace a selected rule while the search field is open.
                // Rebuild the choices without submitting to the replacement.
                if(scope!=null && !online.includes(account,scope)) {
                    clear();
                    choosing=null;
                    sources=null;
                    load();
                    return;
                }
                for(Map.Entry<Item,Integer> row:batch.entrySet()) {
                    Item item=row.getKey();
                    int page=row.getValue();
                    run(()->online.search(account,item,keyword,page),
                            result->finish(item,page,result,null),message->finish(item,page,null,message));
                }
            },message->{ remaining=0; fail(message); });
        }
        void finish(Item source,int page,JSONObject result,Failure failure) {
            remaining--;
            pending.remove(source);
            if(result==null) {
                failed.put(source,page);
                errors.put(source,failure);
            } else {
                JSONArray items=result.optJSONArray("items");
                int before=hits.size();
                if(items!=null) for(int i=0;i<items.length() && hits.size()<MAX_HITS;i++) {
                    JSONObject row=items.optJSONObject(i);
                    if(row!=null && seen.add(source.url+"\n"+row.optString("bookUrl"))) hits.add(row);
                }
                if(hits.size()>before && result.optBoolean("hasMore")) pending.put(source,page+1);
            }
            if(view!=null && choosing==null) view.updateResults();
        }
        void detail(JSONObject hit) {
            selected=hit;
            detailFirst=detailTop=0;
            expanded=false;
            loadDetail(false);
        }
        void loadDetail(boolean retry) {
            cancel();
            detailLogin=null;
            error="";
            draw();
            JSONObject hit=selected,previous=info;
            run(()->new Online(app).searchDetail(hit,previous,retry),detail->{
                existing=detail.existing();
                info=detail.info();
                chapters=detail.chapters();
                previews=detail.previews();
                draw();
                if(chapters==null) {
                    JSONObject book=info;
                    run(()->new Online(app).toc(book),rows->{
                        if(rows.length()==0) { fail("目录中没有可读章节。"); return; }
                        chapters=rows;
                        draw();
                    },this::fail);
                }
            },this::fail);
        }
        void introduction() {
            if(loadingIntro || adding || existing==null || existing.online==null) return;
            loadingIntro=true;
            detailLogin=null;
            error="";
            draw();
            Books.Book current=existing;
            run(()->{
                Online online=new Online(app);
                online.loadIntroduction(current);
                Books.Book updated=new Books(app).local(current.id);
                if(updated==null || updated.intro.isEmpty()) throw new Online.Problem("此书暂无简介");
                return updated;
            },updated->{ existing=updated; loadingIntro=false; draw(); },
                problem->{ loadingIntro=false; fail(problem); });
        }
        void save(Action action,int index) {
            if(adding || chapters==null) return;
            cancel();
            adding=true;
            detailLogin=null;
            error="";
            draw();
            JSONObject book=info;
            JSONArray toc=chapters;
            Books.Book expected=existing;
            run(()->new Online(app).useDetail(book,toc,expected),stored->{
                adding=false;
                existing=stored;
                shelf.add(stored.id);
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

    OnlineSearch(HomeActivity page,Draft draft) {
        this(page,false);
        if(draft!=null && state.account.equals(draft.account())) {
            state.scopeKey=draft.key();
            state.query=draft.query();
        }
    }
    Draft draft() {
        remember();
        return new Draft(state.account,state.scopeKey,state.query);
    }

    void saveLogin(Bundle out) {
        if(state.view!=null || !state.current()) return;
        if(retry!=null && p.awaiting(retry.login())) waiting.save(out,new Waiting(state,retry));
        else if(p.loginAction() instanceof DownloadPanel.Resume) waiting.save(out,new Waiting(state,null));
    }
    void restoreLogin(Bundle saved) {
        String id=saved.getString(LOGIN_KEY);
        if(id==null) return;
        Waiting previous=waiting.take(saved);
        if(previous==null) {
            p.message("原搜索已结束，请重新搜索");
            return;
        }
        if(!previous.session().current() || (previous.retry()==null
                ? !(p.loginAction() instanceof DownloadPanel.Resume) : !previous.retry().login().current(p))) {
            p.message("书源或账号已变化，请重新搜索");
            return;
        }
        state=previous.session();
        retry=previous.retry();
        if(retry!=null) p.awaitLogin(retry.login(),this::resumeLogin);
    }

    private void signIn(Retry target) {
        remember();
        hide();
        if(p.loginThen(target.login(),this::resumeLogin)) retry=target;
    }
    private void resumeLogin(boolean ok) {
        Retry target=retry;
        retry=null;
        if(!ok || target==null || state.view!=this || !state.current()) return;
        if(target.source()!=null) {
            Failure failure=state.errors.get(target.source());
            if(failure!=null && failure.login()==target.login()) state.more(true,target.source());
        } else if(state.detailLogin==target.login()) {
            if(target.introduction()) state.introduction();
            else state.loadDetail(true);
        }
    }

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
        if(waiting.peek()!=null && waiting.peek().session()==state) waiting.clear();
        if(!state.current()) {
            retry=null;
            close();
            state=new Session(p);
        }
        if(state.view==this) {
            state.indexShelf();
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
        if(state.choosing!=null) {
            hide();
            state.choosing=null;
            render();
            return true;
        }
        if(state.adding) return true;
        if(state.selected==null) { close(); return false; }
        state.cancel();
        state.error="";
        state.selected=state.info=null;
        state.chapters=null;
        state.previews.clear();
        state.existing=null;
        state.detailLogin=null;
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
        tile.addView(new Art(p,row.optString("name")),new FrameLayout.LayoutParams(-1,-1));
        if(row==state.info && state.existing!=null)
            CloudCovers.bind(p,state.existing,tile);
        else if(!row.optString("coverUrl").isEmpty())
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
        if(state.choosing!=null) {
            top("选择书源","返回在线搜书");
            new SearchSourcePicker(p,state.account,state.sources,state.scopeKey,state.reviews,
                    state.choosing,this::selectSource).show(screen,pad);
        }
        else if(state.selected==null) search();
        else details();
        if(state.open!=null) {
            Books.Book book=state.open;
            state.open=null;
            if(state.download) p.downloads(book);
            else p.openOnline(book,book.cloudState==3?-1:state.chapter);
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
        String selected=state.needsChoice?"选择书源":state.scope==null?"全部书源":state.scope.name;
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
                boolean saved=state.shelf.contains(Online.id(hit));
                if(recycled!=null && recycled.getTag()==hit && recycled.isActivated()==saved) return recycled;
                LinearLayout item=inset();
                item.setTag(hit);
                item.setActivated(saved);
                LinearLayout body=p.row();
                body.setPadding(0,p.dp(14),0,p.dp(14));
                body.addView(art(hit,54));
                p.gap(body,15);
                LinearLayout col=p.column();
                LinearLayout heading=p.row();
                p.add(heading,limited(hit.optString("name"),17,INK,2,true),0,AUTO,1);
                if(saved) {
                    p.gap(heading,8);
                    TextView badge=p.line("已在书架",12,GREEN,true);
                    badge.setBackground(p.fill(SOFT,6));
                    badge.setPadding(p.dp(6),p.dp(3),p.dp(6),p.dp(3));
                    heading.addView(badge,AUTO,AUTO);
                }
                col.addView(heading);
                String byline=join(hit,"author","kind");
                if(!byline.isEmpty()) {
                    p.gap(col,5);
                    col.addView(p.line(byline,14,SUB,false));
                }
                p.gap(col,5);
                int flags=state.reviews.getOrDefault(hit.optString("sourceUrl"),0);
                TextView from=p.line(join(hit,"sourceName","lastChapter"),13,GREEN,false);
                if(flags==0) col.addView(from);
                else {
                    LinearLayout meta=p.row();
                    SourceReviews.Badges badges=new SourceReviews.Badges(p);
                    badges.bind(flags);
                    meta.addView(badges);
                    p.add(meta,from,0,AUTO,1);
                    col.addView(meta);
                }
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
        state.indexShelf();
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
        if(state.needsChoice) { choose(); return; }
        String keyword=input.getText().toString().trim();
        if(keyword.isEmpty()) {
            input.requestFocus();
            input.setError("请输入书名或作者");
            return;
        }
        hide();
        Item target=state.scope;
        if(target==null && state.sources.size()==1) target=state.sources.get(0);
        if(target!=null && target.web!=null) {
            WebSourceActivity.open(p,state.account,target,keyword,false);
            return;
        }
        state.search(keyword);
    }
    private void choose() {
        hide();
        remember();
        state.choosing=new SearchSourcePicker.Filter();
        render();
    }
    private void selectSource(Item item) {
        hide();
        state.choosing=null;
        if(item!=state.scope || state.needsChoice) {
            state.clear();
            state.needsChoice=false;
            state.scope=item;
            state.scopeKey=item==null?SearchScope.ALL:item.version;
            if(state.current()) SearchScope.remember(state.app,state.account,state.scopeKey);
        }
        render();
    }

    private void updateResults() {
        int count=state.hits.size();
        List<Item> web=new ArrayList<>();
        if(state.scope==null && !state.needsChoice)
            for(Item item:state.sources) if(item.web!=null) web.add(item);
        boolean searching=state.remaining>0;
        stop.setVisibility(searching?View.VISIBLE:View.GONE);
        busy.setVisibility(searching?View.VISIBLE:View.INVISIBLE);
        status.setText(state.needsChoice?"请重新选择":state.term.isEmpty()?(state.scope==null?state.sources.size()+" 个可用书源":"仅搜此书源"):
                (searching?"搜索中 · ":"")+"找到 "+count+" 本");
        feedback.removeAllViews();
        p.gap(feedback,16);
        if(state.needsChoice) {
            feedback.addView(p.label(SearchScope.INVALID.equals(state.scopeKey)?
                    "无法读取上次的搜书范围，请重新选择书源。":"原书源已停用、移除或更新，请重新选择书源。",15,INK,true));
        } else if(state.term.isEmpty()) {
            feedback.addView(p.label("输入书名或作者，搜索已启用的书源。",15,INK,true));
            p.gap(feedback,8);
            String note=state.scope!=null && state.scope.web!=null || web.size()==1 && state.sources.size()==1 ?
                    "搜索将在此书源的网站中打开。":!web.isEmpty() ?
                    "网页书源需单独打开。可在搜索结果中点选，或切换到单个书源。":state.scope==null?"搜索时会把关键词发送给所选书源。可点「全部书源」改用单个书源。":"关键词只发给这个书源。下次搜书会保留此选择。";
            if(state.scope==null && state.sources.size()>BATCH) note+="每次最多搜索 "+BATCH+" 个书源。";
            feedback.addView(p.label(note,14,SUB,false));
        } else if(!searching) {
            if(!state.error.isEmpty()) feedback.addView(p.label(state.error,14,SUB,false));
            if(!web.isEmpty()) {
                for(Item item:web.subList(0,Math.min(web.size(),BATCH))) {
                    feedback.addView(link("在「"+item.name+"」中搜索",()->
                            WebSourceActivity.open(p,state.account,item,state.term,false)),FULL,AUTO);
                }
                if(web.size()>BATCH) feedback.addView(link("选择其他书源",this::choose),FULL,AUTO);
            }
            if(web.isEmpty() && count==0 && state.error.isEmpty() && state.failed.isEmpty() && state.pending.isEmpty()) {
                feedback.addView(p.label("没有找到相关书籍",18,INK,true));
                p.gap(feedback,8);
                feedback.addView(p.label("试试更短的关键词，或切换书源。",14,SUB,false));
            }
            if(!state.failed.isEmpty() && count<MAX_HITS) {
                Item example=state.failed.keySet().iterator().next();
                String message=state.failed.size()==1?example.name+" · "+state.errors.get(example).message:
                        state.failed.size()+" 个书源未完成搜索";
                feedback.addView(limited(message,14,SUB,3,false));
                List<Item> locked=new ArrayList<>();
                for(Item item:state.failed.keySet()) if(state.errors.get(item).login!=null) locked.add(item);
                if(!locked.isEmpty()) feedback.addView(link(locked.size()==1?"登录后重试":"选择书源登录",
                        ()->chooseLogin(locked)),FULL,AUTO);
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
    private void chooseLogin(List<Item> locked) {
        if(locked.size()==1) { login(locked.get(0)); return; }
        String[] names=new String[locked.size()];
        for(int i=0;i<names.length;i++) names[i]=locked.get(i).name;
        picker=new AlertDialog.Builder(p).setTitle("选择书源登录")
                .setItems(names,(d,i)->login(locked.get(i))).setNegativeButton("取消",null).show();
        picker.setOnDismissListener(d->picker=null);
    }
    private void login(Item item) {
        Failure failure=state.errors.get(item);
        if(failure==null || failure.login==null) return;
        signIn(new Retry(failure.login,item,false));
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
        String intro=state.existing!=null && !state.existing.intro.isEmpty()?state.existing.intro:join(row,"intro");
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
        } else if(state.existing!=null && state.existing.online!=null) {
            SourceSessions.LoginRequired login=state.detailLogin;
            TextView fetch=link(state.loadingIntro?"正在获取简介…":login==null?"获取简介":"登录后获取简介",
                    login==null?state::introduction:()->signIn(new Retry(login,null,true)));
            fetch.setEnabled(!state.loadingIntro && !state.adding);
            header.addView(fetch,AUTO,AUTO);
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
            SourceSessions.LoginRequired login=state.detailLogin;
            if(login!=null) header.addView(link("登录后继续",()->signIn(new Retry(login,null,false))),FULL,AUTO);
            header.addView(link("重试",()->state.loadDetail(true)),FULL,AUTO);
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
                    line.addView(p.line("",12,SUB,false));
                } else line=(LinearLayout)recycled;
                JSONObject chapter=getItem(pos);
                LinearLayout labels=(LinearLayout)line.getChildAt(0);
                TextView group=(TextView)labels.getChildAt(0);
                group.setText(chapter.optString("volume"));
                group.setVisibility(group.length()==0?View.GONE:View.VISIBLE);
                ((TextView)labels.getChildAt(1)).setText(chapter.optString("name"));
                TextView badge=(TextView)line.getChildAt(1);
                boolean preview=state.previews.get(pos);
                badge.setText(preview?"试读":"付费");
                badge.setVisibility(preview || chapter.optBoolean("isVip") || chapter.optBoolean("isPay")?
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
        TextView add=p.button(state.existing!=null?"离线下载":"加入书架",false,()->{
            remember();
            state.save(state.existing!=null?Action.DOWNLOAD:Action.ADD,-1);
        });
        add.setEnabled(!state.adding);
        p.add(buttons,add,0,AUTO,1);
        p.gap(buttons,12);
        String readTitle=state.existing==null?"开始阅读":state.existing.cloudState==3?"选择进度":"继续阅读";
        TextView read=p.button(readTitle,true,()->{
            remember();
            state.save(Action.READ,-1);
        });
        read.setEnabled(!state.adding);
        p.add(buttons,read,0,AUTO,1.3f);
        screen.addView(buttons,FULL,AUTO);
        if(state.adding) busy.setVisibility(View.VISIBLE);
    }
}
