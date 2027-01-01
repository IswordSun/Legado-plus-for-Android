// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.io.InputStream;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.legado.plus.Sources.Item;

import static org.legado.plus.Page.*;

/** Source management in Discover. Only explicit confirmation commits import previews. */
final class SourceManager {
    private static final int LOGIN=42, PICK=41, EDIT_LIMIT=128*1024;
    private static final String[] FILTERS={"全部","已启用","已停用"};
    // The indices are the paragraph/chapter bits shared with ReaderReviews.
    private static final String[] REVIEW_FILTERS={"不限评论","含段评","含章评","段评和章评都有"};
    private enum Mode { LIST, DETAIL, INFO, GROUP, EDIT, FIELD, PASTE, PREVIEW }

    // Rotation may retain text and the exact snapshot being edited. Never parcel
    // source URLs, JSON or file contents into Android's activity state.
    private static final class State {
        final String account;
        Sources sources;
        List<Item> items=Collections.emptyList();
        Map<String,Integer> reviews=Collections.emptyMap();
        Sources.Preview preview;
        Mode mode=Mode.LIST;
        int filter,reviewMask,first,offset;
        String query="",group;
        OnlineSearch.Draft search;
        Item target;
        SourceRule.Field field;
        boolean selecting;
        final Set<String> selected=new LinkedHashSet<>();
        String original="",draft="",tags="";
        State(String id) { account=id; }
    }

    private final HomeActivity p;
    private final int pad;
    private final LinearLayout screen,content;
    private final ProgressBar progress;
    private State state;
    private Executor io;
    private boolean busy,writing,sharedAtRender;
    private Uri pending;
    private EditText input,groupInput;
    private ListView list;
    private final List<Item> matches=new ArrayList<>();
    private final List<View> actions=new ArrayList<>();
    private TextView count,all;
    private final TextView[] filters=new TextView[FILTERS.length];

    SourceManager(HomeActivity page,Bundle saved) {
        p=page;
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?14:20);
        String account=DavAccount.get(p).id;
        Object kept=saved==null?null:p.getLastNonConfigurationInstance();
        state=kept instanceof State && ((State)kept).account.equals(account)?(State)kept:new State(account);
        screen=p.column();
        screen.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if(Build.VERSION.SDK_INT>=30) screen.setOnApplyWindowInsetsListener((v,insets)->{
            int ime=insets.getInsets(WindowInsets.Type.ime()).bottom;
            int nav=insets.getInsets(WindowInsets.Type.systemBars()).bottom;
            v.setPadding(0,0,0,Math.max(0,ime-nav));
            return insets;
        });
        progress=new ProgressBar(p,null,android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setVisibility(View.INVISIBLE);
        screen.addView(progress,FULL,p.dp(3));
        content=p.column();
        p.add(screen,content,FULL,0,1);
    }

    Bundle save() { return new Bundle(); }
    void fromSearch(OnlineSearch.Draft draft) { state.search=draft; }
    OnlineSearch.Draft searchDraft() { return state.search; }
    Object retain() {
        if(writing) return null;
        remember();
        return state;
    }
    private void remember() {
        if(list!=null && list.getChildCount()>0) {
            state.first=list.getFirstVisiblePosition();
            state.offset=list.getChildAt(0).getTop();
        }
        if(input!=null && state.mode!=Mode.LIST) state.draft=input.getText().toString();
        if(groupInput!=null) state.tags=groupInput.getText().toString();
    }

    void show(LinearLayout root,Executor executor) {
        io=executor;
        boolean attach=screen.getParent()==null;
        if(attach) {
            root.removeAllViews();
            root.addView(screen,FULL,FULL);
        }
        if(busy) return;
        String id=DavAccount.get(p).id;
        if(!state.account.equals(id)) { clear(); state=new State(id); pending=null; }
        if(state.sources==null) {
            if(attach) content.addView(p.label("正在读取书源…",15,SUB,false));
            reload();
        } else if(state.mode==Mode.LIST && !state.selecting) reload();
        else if(attach) render();
    }

    private interface Task<T> { T run() throws Exception; }
    private <T> void run(Task<T> task,Consumer<T> done) {
        if(busy) return;
        busy=true;
        progress.setVisibility(View.VISIBLE);
        io.execute(()->{
            try {
                T result=task.run();
                p.runOnUiThread(()->{ if(finished()) done.accept(result); });
            } catch(Exception e) {
                String error=e instanceof Dav.Problem?e.getMessage():"操作失败，请检查书源格式和本机存储空间。";
                p.runOnUiThread(()->{
                    if(!finished()) return;
                    if(state.sources==null) {
                        pending=null;
                        clear();
                        top("书源管理","返回发现");
                        content.addView(p.label(error,15,INK,false));
                        p.gap(content,16);
                        content.addView(p.button("重试",true,this::reload));
                    } else new AlertDialog.Builder(p).setTitle("操作未完成").setMessage(error)
                            .setPositiveButton("知道了",null).show();
                });
            }
        });
    }
    private boolean finished() {
        busy=writing=false;
        if(p.isDestroyed() || p.isFinishing() || screen.getParent()==null) return false;
        progress.setVisibility(View.INVISIBLE);
        if(!state.account.equals(DavAccount.get(p).id)) {
            state=new State(DavAccount.get(p).id);
            pending=null;
            reload();
            return false;
        }
        return true;
    }
    // Sorting and loading happen on the I/O executor. Each keystroke filters
    // the same ordered summaries without re-reading or re-sorting the rules.
    private static final class Catalog {
        final Sources sources;
        final List<Item> items;
        final Map<String,Integer> reviews;
        Catalog(Page page,State previous) throws Exception {
            sources=Sources.load(page);
            items=sources==previous.sources?previous.items:sources.items();
            reviews=sources==previous.sources?previous.reviews:sources.reviews(page);
        }
    }
    private void reload() {
        run(()->new Catalog(p,state),fresh->{
            remember();
            boolean redraw=state.sources!=fresh.sources || list==null || sharedAtRender!=shared();
            state.sources=fresh.sources;
            state.items=fresh.items;
            state.reviews=fresh.reviews;
            if(redraw) render();
            if(pending!=null) openFile();
        });
    }

    private interface Change { void apply(Sources sources) throws Exception; }
    private void commit(Change change,boolean stay,String message) {
        if(busy) return;
        hideKeyboard();
        remember();
        Sources shown=state.sources;
        writing=true;
        run(()->{
            change.apply(shown);
            return new Catalog(p,state);
        },fresh->{
            state.sources=fresh.sources;
            state.items=fresh.items;
            state.reviews=fresh.reviews;
            Item target=state.target;
            if(state.preview!=null) {
                state.query="";
                state.group=null;
                state.filter=state.reviewMask=state.first=state.offset=0;
            }
            state.target=null;
            if(stay && target!=null) for(Item item:fresh.items)
                if(item.url.equals(target.url)) { state.target=item; break; }
            state.mode=state.target==null?Mode.LIST:Mode.DETAIL;
            state.selecting=false;
            state.selected.clear();
            state.preview=null;
            state.original=state.draft=state.tags="";
            render();
            if(!message.isEmpty()) p.message(message);
        });
    }

    boolean back() {
        if(busy) return true;
        if(state.mode==Mode.LIST && !state.selecting) {
            hideKeyboard();
            return false;
        }
        remember();
        boolean dirty=input!=null && state.mode!=Mode.LIST && !state.original.equals(state.draft);
        if(groupInput!=null) dirty|=!state.tags.equals(state.target==null?"":state.target.group);
        if(dirty) new AlertDialog.Builder(p).setTitle("放弃未保存的修改？")
                .setNegativeButton("继续编辑",null)
                .setPositiveButton("放弃",(d,w)->leave()).show();
        else leave();
        return true;
    }
    private void leave() {
        hideKeyboard();
        if(state.mode==Mode.LIST) {
            state.selecting=false;
            state.selected.clear();
        }
        if(state.mode==Mode.DETAIL) state.target=null;
        state.mode=state.target==null?Mode.LIST:Mode.DETAIL;
        state.preview=null;
        state.original=state.draft=state.tags="";
        render();
        if(state.mode==Mode.LIST && !state.selecting) reload();
    }
    private void hideKeyboard() {
        p.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(screen.getWindowToken(),0);
        content.requestFocus();
    }
    private void clear() {
        content.removeAllViews();
        content.setPadding(pad,0,pad,0);
        content.setFocusableInTouchMode(true);
        content.requestFocus();
        list=null;
        input=groupInput=null;
        actions.clear();
    }
    private void render() {
        clear();
        switch(state.mode) {
            case LIST: library(); break;
            case DETAIL: details(); break;
            case GROUP: case INFO: metadata(); break;
            case PASTE: case EDIT: editor(); break;
            case FIELD: fieldEditor(); break;
            case PREVIEW: preview(); break;
        }
    }

    private LinearLayout top(String title,String desc) {
        LinearLayout row=p.row();
        row.setMinimumHeight(p.dp(56));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(FULL,AUTO);
        params.setMargins(-p.dp(10),0,0,p.dp(6));
        content.addView(row,params);
        p.tool(row,"back",desc,p::onBackPressed);
        p.add(row,p.line(title,21,INK,true),0,AUTO,1);
        return row;
    }
    private TextView link(String title,Runnable action) {
        TextView t=p.line(title,15,GREEN,true);
        t.setGravity(Gravity.CENTER);
        t.setMinimumWidth(p.dp(48));
        t.setMinimumHeight(p.dp(48));
        p.action(t,null,()->{ if(!busy) action.run(); });
        return t;
    }
    private LinearLayout scroll() {
        ScrollView pane=new ScrollView(p);
        LinearLayout body=p.column();
        body.setPadding(0,0,0,p.dp(18));
        pane.addView(body,FULL,AUTO);
        p.add(content,pane,FULL,0,1);
        return body;
    }

    private void library() {
        List<Item> items=state.items;
        sharedAtRender=shared();
        if(state.selecting) {
            LinearLayout row=p.row();
            row.setMinimumHeight(p.dp(56));
            row.addView(link("取消",this::back));
            count=p.line("",18,INK,true);
            count.setGravity(Gravity.CENTER);
            p.add(row,count,0,AUTO,1);
            all=link("",()->{
                if(state.selected.size()==matches.size()) state.selected.clear();
                else for(Item item:matches) state.selected.add(item.url);
                selection();
            });
            row.addView(all);
            content.addView(row);
        } else {
            LinearLayout row=top("书源管理",state.search==null?"返回发现":"返回在线搜书");
            if(!items.isEmpty()) {
                row.addView(link("多选",()->select(null)));
                p.tool(row,"plus","导入书源",this::choose);
                search();
            } else {
                LinearLayout body=scroll();
                p.gap(body,22);
                LinearLayout card=p.column();
                card.setBackground(p.fill(SOFT,20));
                card.setPadding(pad,p.dp(22),pad,p.dp(22));
                card.addView(new Glyph(p,"rows",GREEN,28),p.dp(30),p.dp(34));
                p.gap(card,14);
                card.addView(p.label("还没有书源",21,INK,true));
                p.gap(card,8);
                card.addView(p.label("从手机选择书源文件，或粘贴 JSON。导入前可以核对书源名称和网址。",15,SUB,false));
                p.gap(card,24);
                card.addView(p.button("导入书源",true,this::choose));
                body.addView(card);
                body.addView(syncLink());
                return;
            }
        }
        list=new ListView(p);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        if(!state.selecting) list.addFooterView(syncLink(),null,false);
        rows=new Rows();
        list.setAdapter(rows);
        p.add(content,list,FULL,0,1);
        if(state.selecting) bulk();
        filter(false);
    }
    private boolean shared() {
        DavAccount a=DavAccount.get(p);
        return !a.id.isEmpty() && a.sources;
    }
    private View syncLink() {
        LinearLayout row=p.row();
        row.setPadding(0,p.dp(14),0,p.dp(16));
        row.addView(new Glyph(p,"Kindle",SUB,18),p.dp(22),p.dp(24));
        p.gap(row,7);
        String status=shared()?"WebDAV 已开启书源同步":"在 WebDAV 中开启「书源规则」同步";
        p.add(row,p.label(status,13,SUB,false),0,AUTO,1);
        row.addView(new Glyph(p,"next",SUB,16),p.dp(20),p.dp(23));
        p.action(row,status,()->{ if(!busy) p.startActivity(new Intent(p,CloudActivity.class)); });
        return row;
    }

    private void search() {
        LinearLayout row=p.row();
        row.setBackground(p.fill(SOFT,14));
        row.setPadding(p.dp(12),0,0,0);
        row.addView(new Glyph(p,"search",SUB,18),p.dp(18),p.dp(44));
        input=new EditText(p);
        input.setSingleLine();
        input.setTextSize(15);
        input.setTextColor(INK);
        input.setHintTextColor(SUB);
        input.setBackground(null);
        input.setPadding(p.dp(9),0,p.dp(4),0);
        input.setHint("搜索名称、网址或分组");
        input.setContentDescription("搜索名称、网址或分组");
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setText(state.query);
        input.setOnEditorActionListener((v,a,k)->{ hideKeyboard();return true; });
        p.add(row,input,0,p.dp(46),1);
        TextView reset=link("清除",()->{ input.setText("");hideKeyboard(); });
        reset.setVisibility(state.query.isEmpty()?View.GONE:View.VISIBLE);
        row.addView(reset);
        if(!state.reviews.isEmpty() || state.reviewMask!=0) {
            View divider=new View(p);
            divider.setBackgroundColor(Page.LINE);
            row.addView(divider,Math.max(1,p.dp(.6f)),p.dp(20));
            LinearLayout reviews=p.row();
            reviews.setGravity(Gravity.CENTER);
            reviews.setPadding(p.dp(10),0,p.dp(10),0);
            reviews.addView(new Glyph(p,"filter",GREEN,16),p.dp(18),p.dp(48));
            p.gap(reviews,3);
            String label=state.reviewMask==0?"评论":state.reviewMask==3?"段评+章评":REVIEW_FILTERS[state.reviewMask];
            reviews.addView(p.line(label,13,GREEN,true));
            p.action(reviews,"筛选评论",this::reviewFilter);
            reviews.setSelected(state.reviewMask!=0);
            row.addView(reviews);
        }
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(Editable s) {
                state.query=s.toString();
                reset.setVisibility(s.length()==0?View.GONE:View.VISIBLE);
                filter(true);
            }
        });
        content.addView(row);
        LinearLayout bar=p.row();
        bar.setPadding(0,p.dp(5),0,p.dp(5));
        for(int i=0;i<FILTERS.length;i++) {
            int idx=i;
            TextView t=filters[i]=link(FILTERS[i],()->{ state.filter=idx;filter(true); });
            t.setTextSize(14);
            p.add(bar,t,0,AUTO,i==0?.85f:1.05f);
        }
        LinearLayout group=p.row();
        group.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        String label=state.group==null?"全部分组":state.group.isEmpty()?"未分组":state.group;
        group.addView(new Glyph(p,"tune",GREEN,16),p.dp(20),p.dp(48));
        group.addView(p.line(label,13,GREEN,true));
        p.action(group,label,this::groups);
        p.add(bar,group,0,AUTO,1.6f);
        content.addView(bar);
        p.rule(content);
    }
    private void reviewFilter() {
        if(busy) return;
        hideKeyboard();
        new AlertDialog.Builder(p).setTitle("按评论类型筛选")
                .setSingleChoiceItems(REVIEW_FILTERS,state.reviewMask,(d,mask)->{
                    d.dismiss();
                    if(mask==state.reviewMask) return;
                    state.reviewMask=mask;
                    state.first=state.offset=0;
                    render();
                }).setNegativeButton("取消",null).show();
    }

    private static List<String> tags(Item item) {
        List<String> names=new ArrayList<>();
        for(String s:item.group.split("[,，]")) if(!s.trim().isEmpty()) names.add(s.trim());
        return names;
    }
    private void groups() {
        if(busy) return;
        TreeSet<String> tags=new TreeSet<>();
        for(Item item:state.items) tags.addAll(tags(item));
        List<String> options=new ArrayList<>(tags);
        options.add(0,"未分组");
        options.add(0,"全部分组");
        int index=state.group==null?0:state.group.isEmpty()?1:options.lastIndexOf(state.group);
        new AlertDialog.Builder(p).setTitle("按分组查看")
            .setSingleChoiceItems(options.toArray(new String[0]),index,(d,i)->{
                d.dismiss();
                state.group=i==0?null:i==1?"":options.get(i);
                state.first=state.offset=0;
                hideKeyboard();
                render();
            }).setNegativeButton("取消",null).show();
    }
    private Rows rows;
    private void filter(boolean changed) {
        matches.clear();
        String q=state.query.trim().toLowerCase(Locale.ROOT);
        for(Item item:state.items) {
            if(state.filter!=0 && item.enabled!=(state.filter==1)) continue;
            if(state.reviewMask!=0 && (SourceReviews.labels(state.reviews.getOrDefault(item.url,0))&state.reviewMask)!=state.reviewMask)
                continue;
            if(state.group!=null) {
                List<String> tags=tags(item);
                if(state.group.isEmpty()?!tags.isEmpty():!tags.contains(state.group)) continue;
            }
            if(!item.matches(q)) continue;
            matches.add(item);
        }
        if(state.selecting) selection();
        else {
            for(int i=0;i<FILTERS.length;i++) {
                TextView t=filters[i];
                t.setTextColor(i==state.filter?GREEN:SUB);
                t.setSelected(i==state.filter);
                t.setBackground(i==state.filter?p.fill(SOFT,12):null);
            }
            rows.notifyDataSetChanged();
        }
        if(changed) state.first=state.offset=0;
        list.setSelectionFromTop(Math.min(state.first,Math.max(matches.size()-1,0)),state.offset);
    }
    static String site(Item item) {
        Uri u=Uri.parse(item.url);
        String site=u.getHost();
        if(site==null) return item.url.split("[?#]",2)[0];
        return site+(u.getPort()<0?"":":"+u.getPort())+(u.getPath()==null?"":u.getPath());
    }
    private final class Rows extends BaseAdapter {
        public int getCount() { return Math.max(1,matches.size()); }
        public Item getItem(int i) { return matches.isEmpty()?null:matches.get(i); }
        public long getItemId(int i) { return i; }
        public boolean isEnabled(int i) { return false; }
        public View getView(int i,View old,ViewGroup parent) {
            if(matches.isEmpty()) {
                TextView empty=p.label("没有符合条件的书源",15,SUB,false);
                empty.setGravity(Gravity.CENTER);
                empty.setMinimumHeight(p.dp(108));
                return empty;
            }
            Row row=old instanceof Row?(Row)old:new Row();
            row.bind(matches.get(i));
            return row;
        }
    }
    private void login(Item item) {
        if(busy || state.selecting) return;
        if(!item.enabled) { p.message("请先启用书源");return; }
        hideKeyboard();
        remember();
        SourceRule rule=state.sources.rules.get(item.url);
        if(item.web!=null) {
            WebSourceActivity.open(p,state.account,item,"",true);
            return;
        }
        try { if(!rule.formLogin()) SourceSessions.address(p,rule); }
        catch(Online.Problem unsupported) {
            new AlertDialog.Builder(p).setTitle("此书源暂不支持本机登录")
                    .setMessage(unsupported.getMessage()).setPositiveButton("知道了",null).show();
            return;
        }
        Runnable open=()->p.startActivityForResult(new Intent(p,SourceLoginActivity.class)
                .putExtra("url",item.url).putExtra("account",state.account)
                .putExtra("version",rule.version),LOGIN);
        if(!SourceSessions.saved(p,state.account,item)) { open.run(); return; }
        new AlertDialog.Builder(p).setTitle("本机登录")
                .setMessage("手机已保存「"+item.name+"」的登录状态。清除后仍可阅读已下载的章节。")
                .setPositiveButton("重新登录",(d,w)->open.run())
                .setNegativeButton("取消",null)
                .setNeutralButton("清除本机登录",(d,w)->{
                    SourceSessions.clear(p,state.account,rule);
                    render();
                    p.message("已清除本机登录");
                }).show();
    }

    private void helpKindle(Item item) {
        if(busy || !item.enabled) return;
        p.startActivityForResult(new Intent(p,org.legado.companion.MainActivity.class)
                .setAction("org.legado.plus.SOURCE_LOGIN")
                .putExtra("sourceCaption",item.name).putExtra("loginHost",item.loginHost),LOGIN);
    }

    private final class Row extends LinearLayout {
        final TextView initial,title,sub,kind,login;
        final SourceReviews.Badges badges;
        final Switch toggle;
        final CheckBox check;
        Item item;
        Row() {
            super(p);
            setOrientation(VERTICAL);
            LinearLayout row=p.row(),info=p.row(),text=p.column();
            info.setPadding(0,p.dp(13),p.dp(4),p.dp(13));
            initial=p.label("",18,GREEN,true);
            initial.setGravity(Gravity.CENTER);
            initial.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            info.addView(initial,p.dp(42),p.dp(42));
            p.gap(info,12);
            title=p.line("",16,INK,true);
            sub=p.line("",13,SUB,false);
            text.addView(title,FULL,AUTO);
            p.gap(text,4);
            LinearLayout meta=p.row();
            badges=new SourceReviews.Badges(p);
            meta.addView(badges);
            p.add(meta,sub,0,AUTO,1);
            text.addView(meta,FULL,AUTO);
            p.add(info,text,0,AUTO,1);
            p.add(row,info,0,AUTO,1);
            login=link("登录",()->login(item));
            row.addView(login);
            toggle=new Switch(p);
            toggle.setMinHeight(p.dp(48));
            toggle.setMinWidth(p.dp(48));
            row.addView(toggle);
            check=new CheckBox(p);
            check.setClickable(false);
            check.setFocusable(false);
            check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(check);
            kind=p.line("",13,GREEN,true);
            row.addView(kind);
            addView(row,FULL,AUTO);
            p.rule(this);
            if(state.mode==Mode.PREVIEW) return;
            p.action(state.selecting?row:info,null,()->{
                if(busy) return;
                if(state.selecting) {
                    if(!state.selected.add(item.url)) state.selected.remove(item.url);
                    selection();
                } else {
                    remember();
                    state.target=item;
                    state.mode=Mode.DETAIL;
                    hideKeyboard();
                    render();
                }
            });
            if(!state.selecting) info.setOnLongClickListener(v->{ select(item);return true; });
            toggle.setOnClickListener(v->{
                toggle.setChecked(item.enabled);
                String url=item.url;
                boolean on=!item.enabled;
                commit(s->s.setEnabled(p,Collections.singleton(url),on),false,"");
            });
        }
        void bind(Item value) {
            item=value;
            boolean preview=state.mode==Mode.PREVIEW;
            String name=value.name.trim();
            initial.setText(name.isEmpty()?"源":name.substring(0,name.offsetByCodePoints(0,1)));
            initial.setBackground(p.fill(item.enabled?SOFT:LINE,14));
            initial.setTextColor(item.enabled?GREEN:SUB);
            title.setText(value.name);
            sub.setText((value.publicReading?"公开阅读 · ":value.group.isEmpty()?"":value.group+" · ")+site(value));
            check.setVisibility(state.selecting?VISIBLE:GONE);
            check.setChecked(state.selected.contains(value.url));
            getChildAt(0).setSelected(check.isChecked());
            badges.bind(preview?state.preview.reviewFlags(item,state.reviews):state.reviews.getOrDefault(item.url,0));
            boolean showLogin=!preview && !state.selecting && item.enabled && item.loginHost!=null;
            login.setVisibility(showLogin?VISIBLE:GONE);
            boolean saved=item.web==null && showLogin && SourceSessions.saved(p,state.account,item);
            login.setText(saved?"管理登录":"登录");
            login.setContentDescription((saved?"管理登录 ":"登录 ")+name);
            toggle.setVisibility(preview || state.selecting?GONE:VISIBLE);
            toggle.setChecked(value.enabled);
            toggle.setContentDescription((value.enabled?"停用":"启用")+name);
            kind.setVisibility(preview?VISIBLE:GONE);
            if(preview) kind.setText(value.enabled?"启用":"停用");
        }
    }

    private void select(Item first) {
        if(busy || matches.isEmpty()) return;
        remember();
        hideKeyboard();
        state.selecting=true;
        if(first!=null) state.selected.add(first.url);
        render();
    }
    private void bulk() {
        p.rule(content);
        LinearLayout bar=p.row();
        bar.setPadding(0,p.dp(8),0,p.dp(8));
        String[] titles={"启用","停用","分组","删除"};
        for(int i=0;i<titles.length;i++) {
            int action=i;
            if(i>0) p.gap(bar,6);
            TextView button=p.button(titles[i],false,()->{
                if(busy || state.selected.isEmpty()) return;
                List<String> urls=new ArrayList<>(state.selected);
                if(action<2) commit(s->s.setEnabled(p,urls,action==0),false,"已"+titles[action]+" "+urls.size()+" 个书源");
                else if(action==2) { remember();state.mode=Mode.GROUP; render(); }
                else remove(urls);
            });
            button.setPadding(p.dp(2),p.dp(6),p.dp(2),p.dp(6));
            if(i==3) { button.setTextColor(Page.ERROR);button.setBackground(p.fill(Page.night?0xff422a26:0xfff8eae6,14)); }
            p.add(bar,button,0,AUTO,1);
            actions.add(button);
        }
        content.addView(bar);
    }
    private void selection() {
        int n=state.selected.size();
        all.setText(n!=0 && n==matches.size()?"全不选":"全选");
        count.setText("已选 "+n+" 个");
        for(View v:actions) { v.setEnabled(n>0);v.setAlpha(n>0?1:.4f); }
        rows.notifyDataSetChanged();
    }
    private void remove(Collection<String> urls) {
        String which=state.target==null?"选中的 "+urls.size()+" 个书源":"「"+state.target.name+"」";
        new AlertDialog.Builder(p).setTitle("删除"+which+"？")
                .setMessage("已加入书架的书会保留，更新章节时可能需要换源。"+
                        (shared()?"同步后，其他设备也会删除对应书源。":""))
                .setNegativeButton("取消",null)
                .setPositiveButton("删除",(d,w)->commit(s->s.delete(p,urls),false,"已删除书源")).show();
    }

    private void details() {
        Item item=state.target;
        top("书源详情","返回书源管理");
        LinearLayout body=scroll(),card=p.column();
        card.setBackground(p.fill(SOFT,18));
        card.setPadding(pad,pad,pad,pad);
        TextView name=p.label(item.name,21,INK,true);
        name.setMaxLines(3);
        card.addView(name);
        p.gap(card,9);
        TextView site=p.label(site(item),14,SUB,false);
        site.setTextIsSelectable(true);
        card.addView(site);
        p.gap(card,16);
        card.addView(p.label(item.group.isEmpty()?"未分组":item.group,15,GREEN,true));
        body.addView(card);
        int reviews=state.reviews.getOrDefault(item.url,0);
        if(item.publicReading) {
            p.gap(body,12);
            body.addView(p.label("正文来自官网。仅供试读的章节会单独提示，不会保存为全文。"+
                    ((reviews&SourceReviews.PARAGRAPH)!=0?"第三方段评仅供查看。":"")+
                    "重新导入原书源可停用公开阅读。",15,SUB,false));
        }
        if(item.web!=null) {
            p.gap(body,12);
            body.addView(p.label("网页书源 · 在站点内阅读，登录仅用于本机。",14,SUB,false));
            if(SourceSessions.saved(p,state.account,item)) {
                body.addView(link("清除本机网页数据",()->{
                    SourceSessions.clear(p,state.account,state.sources.rules.get(item.url));
                    render();
                    p.message("已清除本机网页数据");
                }));
            }
        }
        if(reviews!=0) {
            SourceReviews.Badges badges=new SourceReviews.Badges(p);
            badges.bind(reviews);
            p.gap(body,14);
            body.addView(badges);
            if(SourceReviews.pending(reviews)) {
                p.gap(body,6);
                body.addView(p.label("待适配表示书源提供了规则，当前版本还不能加载对应评论。",13,SUB,false));
            }
        }
        p.gap(body,12);
        Switch toggle=new Switch(p);
        toggle.setText("启用书源");
        toggle.setTextColor(INK);
        toggle.setTextSize(16);
        toggle.setChecked(item.enabled);
        toggle.setMinimumHeight(p.dp(56));
        toggle.setOnClickListener(v->{
            toggle.setChecked(item.enabled);
            commit(s->s.setEnabled(p,Collections.singleton(item.url),!item.enabled),true,"");
        });
        body.addView(toggle,FULL,AUTO);
        p.rule(body);
        p.gap(body,18);
        boolean canLogin=item.loginHost!=null && item.enabled;
        boolean saved=item.web==null && canLogin && SourceSessions.saved(p,state.account,item);
        if(item.enabled) {
            LinearLayout actions=p.row();
            if(canLogin) {
                p.add(actions,p.button(saved?"管理本机登录":"在本机登录",!saved,()->login(item)),0,AUTO,1);
                p.gap(actions,10);
            }
            p.add(actions,p.button("仅搜此书源",!canLogin || saved,()->{
                if(busy || !state.account.equals(DavAccount.get(p).id)) return;
                p.searchSource(new OnlineSearch.Draft(state.account,item.version,state.search==null?"":state.search.query()));
            }),0,AUTO,1);
            body.addView(actions,FULL,AUTO);
            p.gap(body,10);
        }
        body.addView(p.button("编辑信息",!item.enabled,()->{
            if(busy) return;
            state.mode=Mode.INFO;
            state.original=state.draft=item.name;
            state.tags=item.group;
            render();
        }));
        p.gap(body,10);
        body.addView(p.button("分项编辑",false,this::chooseField));
        p.gap(body,10);
        body.addView(p.button("编辑规则",false,()->run(()->state.sources.read(item.url),json->{
            if(json.length()>EDIT_LIMIT) {
                p.message("整份规则过长，请使用分项编辑或从文件重新导入");
                return;
            }
            state.mode=Mode.EDIT;
            state.original=state.draft=json;
            render();
        })));
        p.gap(body,12);
        if(canLogin && item.web==null) body.addView(link("帮 Kindle 登录",()->helpKindle(item)),FULL,AUTO);
        TextView remove=link("删除书源",()->remove(Collections.singleton(item.url)));
        remove.setTextColor(Page.ERROR);
        body.addView(remove,FULL,AUTO);
    }

    private EditText field(String hint,String value,boolean code) {
        EditText t=new EditText(p);
        t.setTextSize(code?14:16);
        t.setTextColor(INK);
        t.setText(value);
        t.setContentDescription(hint);
        t.setHint(hint);
        t.setHintTextColor(SUB);
        t.setSaveEnabled(false);
        t.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        if(code) {
            t.setTypeface(Typeface.MONOSPACE);
            t.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            t.setGravity(Gravity.TOP|Gravity.START);
            t.setBackground(p.fill(WHITE,14));
            t.setPadding(p.dp(12),p.dp(12),p.dp(12),p.dp(12));
            t.setFilters(new android.text.InputFilter[]{(src,start,end,dest,dstart,dend)->{
                if(dest.length()-(dend-dstart)+(end-start)<=EDIT_LIMIT) return null;
                p.message("文本过长，请从 JSON 文件导入");
                return dest.subSequence(dstart,dend);
            }});
        } else t.setSingleLine();
        return t;
    }
    private void metadata() {
        boolean bulk=state.mode==Mode.GROUP;
        LinearLayout header=top(bulk?"批量分组":"编辑信息","取消编辑");
        header.addView(link("保存",()->{
            remember();
            String group=state.tags.trim().replace('，',',');
            if(bulk) {
                List<String> ids=new ArrayList<>(state.selected);
                commit(s->s.assign(p,ids,group),false,"已保存书源分组");
            } else {
                String name=state.draft.trim(),url=state.target.url;
                if(name.isEmpty()) { input.setError("请输入书源名称");return; }
                commit(s->s.rename(p,url,name,group),true,"已保存书源信息");
            }
        }));
        LinearLayout body=scroll();
        if(!bulk) {
            body.addView(p.label("书源名称",14,SUB,true));
            input=field("书源名称",state.draft,false);
            body.addView(input,FULL,AUTO);
            p.gap(body,20);
        }
        body.addView(p.label("书源分组",14,SUB,true));
        groupInput=field("书源分组",state.tags,false);
        body.addView(groupInput,FULL,AUTO);
        p.gap(body,6);
        String text=bulk?"将替换选中的 "+state.selected.size()+" 个书源的原有分组。":"";
        body.addView(p.label(text+"多个分组用逗号分隔，留空可移出全部分组。",14,SUB,false));
    }
    private void chooseField() {
        if(busy) return;
        SourceRule.Field[] fields=SourceRule.Field.values();
        String[] titles=new String[fields.length];
        for(int i=0;i<fields.length;i++) titles[i]=fields[i].title;
        String url=state.target.url;
        new AlertDialog.Builder(p).setTitle("选择规则字段").setItems(titles,(d,i)->{
            SourceRule.Field field=fields[i];
            run(()->state.sources.selector(url,field),selector->{
                if(selector.value.length()>EDIT_LIMIT) {
                    p.message("此字段过长，请编辑文件后重新导入");
                    return;
                }
                state.mode=Mode.FIELD;
                state.field=field;
                state.original=state.draft=selector.value;
                render();
            });
        }).setNegativeButton("取消",null).show();
    }
    private void fieldEditor() {
        SourceRule.Field field=state.field;
        LinearLayout header=top(field.title,"取消编辑");
        header.addView(link("保存",()->{
            remember();
            String url=state.target.url,value=state.draft;
            commit(s->s.editSelector(p,url,field,value),true,"已保存书源规则");
        }));
        content.addView(p.line(state.target.name,16,INK,true));
        content.addView(p.label(field.path,14,SUB,false));
        p.gap(content,12);
        input=field("规则内容",state.draft,true);
        p.add(content,input,FULL,0,1);
        p.gap(content,12);
    }
    private void editor() {
        boolean paste=state.mode==Mode.PASTE;
        LinearLayout header=top(paste?"粘贴 JSON":"编辑规则","取消编辑");
        header.addView(link(paste?"预览":"保存",()->{
            remember();
            String json=state.draft;
            if(json.trim().isEmpty()) { input.setError("请填写书源 JSON");return; }
            if(paste) run(()->state.sources.preview(json).withReviews(p),this::confirm);
            else {
                String url=state.target.url;
                commit(s->s.edit(p,url,json),true,"已保存书源规则");
            }
        }));
        content.addView(p.label(paste?"支持单个书源或数组。请勿粘贴密码、Cookie 等私密信息。":"请保留 bookSourceUrl。启用状态由列表开关控制。",14,SUB,false));
        p.gap(content,10);
        input=field("书源 JSON",state.draft,true);
        p.add(content,input,FULL,0,1);
        p.gap(content,12);
    }
    private void choose() {
        if(busy) return;
        hideKeyboard();
        new AlertDialog.Builder(p).setTitle("导入书源")
            .setItems(new String[]{"从文件导入","粘贴 JSON"},(d,i)->{
                remember();
                if(i==0) {
                    Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
                    try { p.startActivityForResult(pick,PICK); }
                    catch(ActivityNotFoundException missing) { p.message("请先安装文件选择器"); }
                } else {
                    state.mode=Mode.PASTE;
                    render();
                }
            }).setNegativeButton("取消",null).show();
    }
    boolean result(int request,int result,Intent data) {
        if(request==LOGIN) {
            if(result==Activity.RESULT_OK && state.sources!=null) render();
            return true;
        }
        if(request!=PICK) return false;
        if(result!=Activity.RESULT_OK || data==null) return true;
        Uri uri=data.getData();
        if(uri==null || !"content".equals(uri.getScheme())) {
            p.message("无法读取所选文件");
            return true;
        }
        pending=uri;
        if(io!=null && state.sources!=null && !busy) openFile();
        return true;
    }
    private void openFile() {
        Uri uri=pending;
        pending=null;
        run(()->{
            try(InputStream stream=p.getContentResolver().openInputStream(uri)) {
                if(stream==null) throw new Dav.Problem("无法打开所选文件");
                return state.sources.preview(stream).withReviews(p);
            }
        },this::confirm);
    }
    private void confirm(Sources.Preview preview) {
        hideKeyboard();
        state.mode=Mode.PREVIEW;
        state.preview=preview;
        render();
    }
    private void preview() {
        Sources.Preview changes=state.preview;
        boolean binding=!changes.services.isEmpty();
        top(binding?"公开阅读配置":"导入预览","返回书源管理");
        String summary="新增 "+changes.added+"   ·   更新 "+changes.updated+"   ·   未变 "+changes.unchanged;
        content.addView(p.label(summary,15,GREEN,true));
        p.gap(content,8);
        String notice=binding?"只读取官网公开章节，保留原书源。重新导入原文件可停用。\n"+
                android.text.TextUtils.join("\n",changes.services)+"\n":
                (changes.updated>0?"将覆盖同网址的已有规则。":"")+"请确认来源可信且不含账号凭据。";
        content.addView(p.label(notice+(shared()?"书源会同步至 WebDAV。":""),14,SUB,false));
        p.gap(content,10);
        matches.clear();
        matches.addAll(changes.items);
        ListView review=new ListView(p);
        review.setDivider(null);
        review.setAdapter(new Rows());
        p.add(content,review,FULL,0,1);
        if(changes.added+changes.updated==0)
            content.addView(p.button("完成",true,this::leave));
        else content.addView(p.button(binding?"启用公开阅读":changes.updated>0?"确认覆盖":"确认导入",true,
                ()->commit(s->s.apply(p,changes),false,binding?"已启用公开阅读":"已导入 "+(changes.added+changes.updated)+" 个书源")));
        p.gap(content,12);
    }
}
