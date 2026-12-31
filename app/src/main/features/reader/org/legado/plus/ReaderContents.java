// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.text.Editable;
import android.text.InputFilter;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import java.util.BitSet;
import java.util.concurrent.ExecutorService;
import org.legado.plus.ContentsIndex.Item;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

/** A navigation entry may target a fragment inside a shared physical chapter. */
final class ReaderContents extends BaseAdapter {
    interface Choose { void jump(int spine,String fragment); }
    private final ContentsIndex index;
    private final ExecutorService worker;
    private LinearLayout toolbar,actions,searchBar;
    private TextView expand,resultCount,empty;
    private EditText field;
    private boolean searching;
    private int searchId,savedY;
    private Item savedFirst;
    private BitSet matches;
    private Future<?> searchTask;
    private final Runnable submit=this::runSearch;
    private final List<Item> visible=new ArrayList<>();
    private final BookActivity activity;
    private final Item selected;
    private final ListView list;
    private final Dialog dialog;
    private final Choose choose;
    private final Books.Book book;
    private Future<?> scan;
    private OfflineCheck.Status status,pending;
    static final int ALL=0,SAVED=1,NEW=2;
    private int filter,scanId;
    private TextView summary,allTab,savedTab,newTab,download;
    private final Runnable listener=this::taskChanged;
    private OfflineQueue.Task latest;
    private boolean scrolling,waitingForDownload;

    ReaderContents(BookActivity activity,Books.Book book,List<String> titles,int[] depths,JSONArray navigation,
                   int spine,TxtPosition page,JSONObject data,int offset,ExecutorService worker,Choose choose) {
        List<Item> all=new ArrayList<>();
        this.activity=activity;
        this.book=book;
        this.choose=choose;
        Map<String,Integer> anchors=new HashMap<>();
        JSONArray rows=data.optJSONArray("anchors");
        for(int i=0;rows!=null && i<rows.length();i++) {
            JSONObject r=rows.optJSONObject(i);
            if(r!=null) anchors.put(r.optString("id"),page.offset(r.optInt("start",-1)));
        }
        int active=0,best=-1;
        for(int i=0;navigation!=null && i<navigation.length();i++) {
            JSONObject row=navigation.optJSONObject(i);
            if(row==null) continue;
            Item item=new Item();
            int physical=row.optInt("spine",row.optInt("chapter",-1));
            item.spine=physical<0?-1:book.logical(physical);
            if(item.spine>=titles.size()) item.spine=-1;
            String fallback=item.spine<0?"分卷":titles.get(item.spine);
            item.title=row.optString("title",row.optString("name",fallback));
            item.depth=Math.max(0,row.optInt("depth"));
            item.fragment=row.isNull("fragment")?"":row.optString("fragment","");
            if(item.fragment.startsWith("#")) item.fragment=item.fragment.substring(1);
            if(item.spine==spine) {
                int pos=item.fragment.isEmpty()?0:anchors.getOrDefault(item.fragment,-1);
                if(pos>=0 && pos<=offset && pos>best) {active=all.size();best=pos;}
                else if(best<0) {active=all.size();best=-1;}
            } else if(item.spine>=0 && item.spine<spine && best<0) active=all.size();
            all.add(item);
        }
        if(all.isEmpty()) {
            int level=0;
            for(int i=0;i<titles.size();i++) {
                String volume=book.online==null?null:book.online.volumeAt(i);
                if(volume!=null) {
                    Item group=new Item();
                    group.spine=-1;
                    group.title=volume;
                    all.add(group);
                    level=1;
                }
                if(i==spine) active=all.size();
                Item item=new Item();
                item.spine=i;
                item.title=titles.get(i);
                item.fragment="";
                item.depth=depths!=null && i<depths.length?Math.max(0,depths[i]):level;
                all.add(item);
            }
        }
        if(all.isEmpty()) {
            Item fallback=new Item();
            fallback.title="暂无目录";
            all.add(fallback);
        }
        selected=all.get(active);
        index=new ContentsIndex(all,selected);
        this.worker=worker;
        list=new ListView(activity);
        list.setAdapter(this);
        list.setDivider(null);
        dialog=new Dialog(activity,Page.dialogTheme);
        dialog.getWindow().setBackgroundDrawable(activity.fill(Page.WHITE,22));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        LinearLayout panel=activity.column();
        panel.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        panel.addView(header(page!=null),Page.FULL,Page.AUTO);
        activity.rule(panel);
        empty=activity.label("",14,Page.SUB,false);
        empty.setGravity(Gravity.CENTER);
        list.setEmptyView(empty);
        activity.add(panel,empty,Page.FULL,0,1);
        activity.add(panel,list,Page.FULL,0,1);
        activity.rule(panel);
        LinearLayout tools=activity.row();
        tools.setPadding(activity.dp(6),0,activity.dp(6),0);
        control(tools,"定位当前",this::locate);
        expand=control(tools,"展开全部",this::toggleAll);
        control(tools,"关闭",this::dismiss);
        panel.addView(tools,Page.FULL,Page.AUTO);
        dialog.setContentView(panel);
        dialog.setOnKeyListener((d,key,event)->{
            if(key!=KeyEvent.KEYCODE_BACK || !searching) return false;
            if(event.getAction()==KeyEvent.ACTION_UP) leaveSearch();
            return true;
        });
        rebuild();
    }

    private TextView control(LinearLayout parent,String title,Runnable click) {
        TextView child=activity.label(title,14,Page.GREEN,true);
        child.setMinimumHeight(activity.dp(48));
        child.setGravity(Gravity.CENTER);
        activity.action(child,null,click);
        activity.add(parent,child,0,Page.AUTO,1);
        return child;
    }

    private void toggleAll() {
        boolean open=!index.allOpen();
        index.expand(open);
        rebuild();
        list.setSelection(open?Math.max(0,visible.indexOf(selected)-2):0);
    }

    private void locate() {
        filter=ALL;
        if(searching) leaveSearch();
        if(book.online!=null) styleTabs();
        index.reveal(selected);
        rebuild();
        list.setSelection(Math.max(0,visible.indexOf(selected)-2));
    }

    private LinearLayout searchBar() {
        LinearLayout bar=activity.row();
        field=new EditText(activity);
        field.setSingleLine();
        field.setSaveEnabled(false);
        field.setHint("搜章名、卷名或输入序号");
        field.setTextColor(Page.INK);
        field.setHintTextColor(Page.SUB);
        field.setTextSize(14);
        field.setMinHeight(activity.dp(46));
        field.setBackground(activity.fill(Page.SOFT,14));
        field.setPadding(activity.dp(10),0,activity.dp(8),0);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(100)});
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_EXTRACT_UI|
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        activity.add(bar,field,0,Page.AUTO,1);
        TextView cancel=activity.label("取消",14,Page.GREEN,true);
        cancel.setGravity(Gravity.CENTER);
        activity.action(cancel,"退出目录搜索",this::leaveSearch);
        bar.addView(cancel,activity.dp(48),activity.dp(48));
        field.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_SEARCH && (event==null || event.getKeyCode()!=KeyEvent.KEYCODE_ENTER))
                return false;
            hideKeyboard();
            return true;
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count) {}
            @Override public void afterTextChanged(Editable s) { if(searching) scheduleSearch(); }
        });
        bar.setVisibility(View.GONE);
        return bar;
    }

    private void hideKeyboard() {
        activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(field.getWindowToken(),0);
    }

    private void beginSearch() {
        View top=list.getChildAt(0);
        savedFirst=top==null?null:(Item)top.getTag();
        savedY=top==null?0:top.getTop();
        searching=true;
        toolbar.setVisibility(View.GONE);
        if(actions!=null) actions.setVisibility(View.GONE);
        searchBar.setVisibility(View.VISIBLE);
        resultCount.setVisibility(View.VISIBLE);
        field.requestFocus();
        field.post(()->{
            if(searching && dialog.isShowing())
                activity.getSystemService(InputMethodManager.class).showSoftInput(field,InputMethodManager.SHOW_IMPLICIT);
        });
        scheduleSearch();
    }

    private void cancelSearch() {
        ++searchId;
        field.removeCallbacks(submit);
        if(searchTask!=null) { searchTask.cancel(true); searchTask=null; }
    }

    private void scheduleSearch() {
        cancelSearch();
        matches=null;
        rebuild();
        field.postDelayed(submit,field.length()==0?0:120);
    }

    private void runSearch() {
        int request=searchId;
        String query=field.getText().toString();
        searchTask=worker.submit(()->{
            BitSet found=index.match(query);
            if(found==null) return;
            activity.runOnUiThread(()->{
                if(request!=searchId || !dialog.isShowing()) return;
                searchTask=null;
                matches=found;
                rebuild();
                list.setSelection(0);
            });
        });
    }

    private void leaveSearch() {
        cancelSearch();
        searching=false;
        matches=null;
        hideKeyboard();
        field.setText("");
        searchBar.setVisibility(View.GONE);
        resultCount.setVisibility(View.GONE);
        toolbar.setVisibility(View.VISIBLE);
        if(actions!=null) actions.setVisibility(View.VISIBLE);
        rebuild();
        if(savedFirst!=null) list.setSelectionFromTop(Math.max(0,visible.indexOf(savedFirst)),savedY);
    }

    void show(int initialFilter,Runnable onClose) {
        if(initialFilter!=ALL && book.online!=null) {
            filter=initialFilter;
            styleTabs();
            rebuild();
        }
        dialog.setOnDismissListener(d->{ stop(); onClose.run(); });
        ReaderDisplay.show(dialog);
        var config=activity.getResources().getConfiguration();
        dialog.getWindow().setLayout(activity.dp(Math.min(560,Math.max(1,config.screenWidthDp-24))),
                activity.dp(Math.min(680,Math.max(1,config.screenHeightDp-72))));
        list.setSelection(Math.max(0,visible.indexOf(selected)-2));
        if(book.online!=null) {
            OfflineQueue.get(activity).listen(listener);
            scanCache();
            taskChanged();
        }
    }

    private void scanCache() {
        if(scan!=null) scan.cancel(true);
        int request=++scanId;
        pending=null;
        scan=OfflineCheck.start(activity,book,selected.spine,false,s->{
            if(request==scanId) update(s);
        });
    }

    private void taskChanged() {
        if(!dialog.isShowing()) return;
        OfflineQueue.Task match=null;
        for(OfflineQueue.Task task:OfflineQueue.get(activity).list())
            if(task.updates && book.id.equals(task.bookId)) { match=task; break; }
        boolean busy=match!=null && ("queued".equals(match.state) || "running".equals(match.state));
        if(busy) waitingForDownload=true;
        else if(waitingForDownload) {
            waitingForDownload=false;
            scanCache();
            if(match!=null && "failed".equals(match.state)) activity.message("部分新章未保存，可重试下载");
        }
        latest=match;
        updateButton();
    }

    private void updateButton() {
        if(filter!=NEW || book.online.unreadCount()==0) {
            download.setVisibility(View.GONE);
            return;
        }
        download.setVisibility(View.VISIBLE);
        String state=latest==null?"":latest.state;
        boolean busy="queued".equals(state) || "running".equals(state);
        boolean saved="done".equals(state) && latest.catalog.equals(book.online.catalog)
                && status!=null && status.complete;
        if(saved) for(int i=0;i<status.total;i++) {
            if(book.online.isNew(i) && !status.readable(i)) { saved=false; break; }
        }
        boolean retry="failed".equals(state) && latest.catalog.equals(book.online.catalog);
        download.setEnabled(!busy && !saved);
        download.setText(busy?latest.done+" / "+latest.total+" 章":saved?"已下载":
                needsLogin()?"登录续传":retry?"重试下载":"下载新章");
        download.setTextColor(saved?Page.GREEN:Page.WHITE);
        download.setBackground(activity.fill(saved?Page.SOFT:Page.GREEN,14));
    }

    private boolean needsLogin() {
        return latest!=null && "failed".equals(latest.state) && !latest.loginVersion.isEmpty()
                && latest.catalog.equals(book.online.catalog);
    }
    private void downloadNew() {
        if(status!=null && !status.currentFor(activity,book)) {
            activity.message("书架或目录已更新，请重新打开");
            return;
        }
        if(needsLogin()) {
            DownloadPanel.resumeWithLogin(activity,book,latest,true);
            return;
        }
        if(OfflineQueue.get(activity).enqueueUpdates(book)) waitingForDownload=true;
        else activity.message("暂无可下载的新章");
        taskChanged();
    }

    private void stop() {
        cancelSearch();
        ++scanId;
        if(book.online!=null) OfflineQueue.get(activity).unlisten(listener);
        if(scan!=null) { scan.cancel(true); scan=null; }
        pending=null;
    }

    void dismiss() {
        stop();
        dialog.dismiss();
    }

    private View header(boolean canRefresh) {
        LinearLayout header=activity.column(),head=activity.row(),tabs=activity.row();
        header.setPadding(activity.dp(16),activity.dp(8),activity.dp(16),activity.dp(10));
        activity.add(head,activity.label("目录",19,Page.INK,true),0,Page.AUTO,1);
        toolbar=head;
        activity.tool(head,"search","搜索目录",this::beginSearch);
        header.addView(head);
        searchBar=searchBar();
        header.addView(searchBar);
        resultCount=activity.label("",13,Page.SUB,false);
        resultCount.setPadding(0,activity.dp(4),0,activity.dp(4));
        resultCount.setVisibility(View.GONE);
        header.addView(resultCount);
        if(book.online==null) return header;
        if(canRefresh) {
            TextView refresh=activity.label("刷新目录",14,Page.GREEN,true);
            refresh.setGravity(Gravity.CENTER);
            activity.action(refresh,null,()->{ dismiss(); activity.refreshCatalog(); });
            head.addView(refresh,activity.dp(74),activity.dp(46));
        }
        TextView check=activity.label("检查缓存",14,Page.GREEN,true);
        check.setGravity(Gravity.CENTER);
        activity.action(check,null,()->{
            dismiss();
            OfflinePanel.open(activity,book,selected.spine,choose);
        });
        head.addView(check,activity.dp(74),activity.dp(46));
        allTab=tab(tabs,"全部章节",ALL);
        activity.gap(tabs,5);
        savedTab=tab(tabs,"只看已存",SAVED);
        activity.gap(tabs,5);
        newTab=tab(tabs,"只看新章",NEW);
        header.addView(tabs);
        activity.gap(header,10);
        actions=activity.row();
        summary=activity.label("正在检查本机缓存…",13,Page.SUB,false);
        activity.add(actions,summary,0,Page.AUTO,1);
        download=activity.button("下载新章",true,this::downloadNew);
        download.setTextSize(13);
        actions.addView(download,Page.AUTO,Page.AUTO);
        header.addView(actions);
        styleTabs();
        list.setOnScrollListener(new AbsListView.OnScrollListener(){
            @Override public void onScroll(AbsListView v,int first,int count,int total) {}
            @Override public void onScrollStateChanged(AbsListView v,int state) {
                scrolling=state!=SCROLL_STATE_IDLE;
                if(!scrolling && pending!=null) update(pending);
            }
        });
        return header;
    }

    private TextView tab(LinearLayout tabs,String title,int choice) {
        TextView tab=activity.label(title,13,Page.GREEN,true);
        tab.setGravity(Gravity.CENTER);
        activity.add(tabs,tab,0,activity.dp(44),1);
        activity.action(tab,null,()->{
            if(filter==choice) return;
            filter=choice;
            savedFirst=null;
            if(pending!=null) update(pending);
            rebuild();
            styleTabs();
            int target=searching?0:visible.indexOf(selected);
            list.setSelection(Math.max(0,target-2));
        });
        return tab;
    }

    private void styleTabs() {
        allTab.setSelected(filter==ALL);
        savedTab.setSelected(filter==SAVED);
        newTab.setSelected(filter==NEW);
        int unread=book.online.unreadCount();
        updateButton();
        if(filter==NEW && unread==0) summary.setText("暂无未读新章");
        else if(status!=null) showSummary(status);
        else summary.setText("正在检查本机缓存…");
        for(TextView tab:new TextView[]{allTab,savedTab,newTab}) {
            tab.setTextColor(tab.isSelected()?Page.WHITE:Page.GREEN);
            tab.setBackground(activity.fill(tab.isSelected()?Page.GREEN:Page.SOFT,12));
        }
    }

    private void showSummary(OfflineCheck.Status next) {
        int unread=book.online.unreadCount();
        if(filter==NEW && unread==0) { summary.setText("暂无未读新章"); return; }
        String text="已存 "+next.ready+" / "+next.total+" 章";
        if(next.error!=null && !next.error.isEmpty()) text+=" · 检查中断";
        else if(!next.complete) text+=" · 已检查 "+next.checked+" 章";
        else if(next.broken>0) text+=" · 损坏 "+next.broken+" 章";
        else if(next.unknown>0) text+=" · 未知 "+next.unknown+" 章";
        if(unread>0) text+=" · "+unread+" 章更新";
        summary.setText(text);
    }

    private void update(OfflineCheck.Status next) {
        if(!dialog.isShowing()) return;
        if(scrolling && filter==SAVED) { pending=next; return; }
        pending=null;
        status=next;
        showSummary(next);
        if(filter==NEW) updateButton();
        if(filter!=SAVED) {
            // Retain the existing rows and touch targets while the background scan runs.
            for(int i=0;i<list.getChildCount();i++) {
                LinearLayout row=(LinearLayout)list.getChildAt(i);
                bindStatus((TextView)row.getChildAt(2),(Item)row.getTag());
            }
        } else {
            View top=list.getChildAt(0);
            Item anchor=top==null?null:(Item)top.getTag();
            int y=top==null?0:top.getTop();
            rebuild();
            if(anchor!=null) list.setSelectionFromTop(Math.max(0,visible.indexOf(anchor)),y);
        }
    }

    private void bindStatus(TextView badge,Item item) {
        if(item.group) { badge.setText(""); return; }
        boolean ready=status!=null && status.readable(item.spine);
        boolean damaged=status!=null && status.damaged(item.spine);
        boolean waiting=status==null || !status.checked(item.spine);
        badge.setText(ready?"已存":damaged?"损坏":!waiting?"未存":status!=null && status.complete?"未知":"待查");
        badge.setTextColor(ready?Page.GREEN:damaged?Page.ORANGE:Page.SUB);
    }
    private void rebuild() {
        boolean busy=searching && matches==null;
        if(busy) visible.clear();
        else index.project(visible,matches,switch(filter) {
            case NEW -> book.online::isNew;
            case SAVED -> n->status!=null && status.readable(n);
            default -> null;
        });
        expand.setVisibility(!searching && filter==ALL && index.grouped?View.VISIBLE:View.GONE);
        if(expand.getVisibility()==View.VISIBLE) expand.setText(index.allOpen()?"折叠全部":"展开全部");
        if(searching) resultCount.setText(busy?"正在查找…":field.length()==0?"可跳转 "+visible.size()+" 项":"找到 "+visible.size()+" 项");
        boolean scanning=filter==SAVED && (status==null || !status.complete);
        empty.setText(busy?"":scanning?"正在检查本机缓存…":searching?"未找到匹配的章节":
                filter==NEW?"暂无未读新章":filter==SAVED?"暂无已存章节":"暂无目录");
        notifyDataSetChanged();
    }

    @Override public int getCount() {return visible.size();}
    @Override public Item getItem(int index) {return visible.get(index);}
    @Override public long getItemId(int index) {return index;}

    private CharSequence rowTitle(Item item) {
        if(!searching || item.parent==null) return item.title;
        SpannableStringBuilder title=new SpannableStringBuilder(item.title).append('\n');
        int start=title.length();
        title.append(item.parent.title);
        title.setSpan(new RelativeSizeSpan(.8f),start,title.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        title.setSpan(new ForegroundColorSpan(Page.SUB),start,title.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return title;
    }

    @Override public View getView(int position,View recycled,ViewGroup parent) {
        Item item=getItem(position);
        LinearLayout row=(LinearLayout)recycled;
        if(row==null) {
            row=activity.row();
            TextView arrow=activity.label("",13,Page.GREEN,true);
            arrow.setGravity(Gravity.CENTER);
            row.addView(arrow,activity.dp(54),activity.dp(50));
            TextView name=activity.label("",16,Page.INK,false);
            name.setPadding(0,activity.dp(9),activity.dp(12),activity.dp(9));
            name.setMinimumHeight(activity.dp(50));
            activity.add(row,name,0,Page.AUTO,1);
            if(book.online!=null) {
                TextView badge=activity.label("",12,Page.SUB,true);
                badge.setPadding(0,0,activity.dp(16),0);
                row.addView(badge,Page.AUTO,Page.AUTO);
            }
        }
        boolean group=item.group && !searching;
        row.setTag(item);
        row.setPadding(activity.dp(searching || filter!=ALL?0:Math.min(5,item.depth)*12),0,0,0);
        row.setBackgroundColor(item==selected?Page.SOFT:Page.WHITE);
        TextView arrow=(TextView)row.getChildAt(0),name=(TextView)row.getChildAt(1);
        name.setText(rowTitle(item));
        name.setTextColor(item==selected?Page.GREEN:Page.INK);
        boolean unread=book.online!=null && book.online.isNew(item.spine) && filter!=NEW && !searching;
        arrow.setText(group?(item.open?"−":"＋"):unread?"新章":item.number>0?String.valueOf(item.number):"");
        arrow.setTextSize(group?20:12);
        arrow.setTextColor(unread || group || item==selected?Page.GREEN:Page.SUB);
        String toggleTitle=group?(item.open?"折叠":"展开")+item.title:null;
        Runnable toggle=()->{
            int top=((View)arrow.getParent()).getTop();
            item.open=!item.open;
            rebuild();
            list.setSelectionFromTop(position,top);
        };
        Runnable jump=()->{
            if(item.spine<0) { activity.message("这个目录项没有正文"); return; }
            if(status!=null && !status.currentFor(activity,book)) {
                activity.message("书架或目录已更新，请重新打开");
                dismiss();
                return;
            }
            dismiss();
            choose.jump(item.spine,item.fragment);
        };
        if(book.online!=null) {
            bindStatus((TextView)row.getChildAt(2),item);
            row.setContentDescription(toggleTitle);
            activity.action(row,null,group?toggle:jump);
        } else {
            if(group) activity.action(arrow,toggleTitle,toggle);
            else {
                arrow.setOnClickListener(null);
                arrow.setClickable(false);
                arrow.setContentDescription(null);
                arrow.setForeground(null);
            }
            activity.action(name,item.title,group && item.spine<0?toggle:jump);
        }
        return row;
    }
}
