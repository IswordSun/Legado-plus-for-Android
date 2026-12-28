// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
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
    private static final class Item {
        String title,fragment;
        int spine,depth;
        boolean group,open;
    }
    private final List<Item> all=new ArrayList<>(),visible=new ArrayList<>();
    private final BookActivity activity;
    private final Item selected;
    private final ListView list;
    private final AlertDialog dialog;
    private final Choose choose;
    private final Books.Book book;
    private Future<?> scan;
    private OfflineCheck.Status status,pending;
    private static final int ALL=0,SAVED=1,NEW=2;
    private int filter,scanId;
    private TextView summary,allTab,savedTab,newTab,download;
    private final Runnable listener=this::taskChanged;
    private OfflineQueue.Task latest;
    private boolean scrolling,waitingForDownload;

    ReaderContents(BookActivity activity,Books.Book book,List<String> titles,int[] depths,JSONArray navigation,
                   int spine,TxtPosition page,JSONObject data,int offset,Choose choose) {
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
            item.fragment=row.optString("fragment","");
            if(item.fragment.startsWith("#")) item.fragment=item.fragment.substring(1);
            if(item.spine==spine) {
                int pos=item.fragment.isEmpty()?0:anchors.getOrDefault(item.fragment,-1);
                if(best<0 || pos>best && pos<=offset) {active=all.size();best=Math.max(0,pos);}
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
        selected=all.get(active);
        int depth=selected.depth;
        for(int i=all.size()-2;i>=0;i--) {
            Item item=all.get(i);
            item.group=item.depth<all.get(i+1).depth;
            if(i<active && item.depth<depth) {item.open=true;depth=item.depth;}
        }
        list=new ListView(activity);
        list.setAdapter(this);
        AlertDialog.Builder builder=new AlertDialog.Builder(activity).setView(list).setNegativeButton("关闭",null);
        if(book.online==null) builder.setTitle("目录");
        else builder.setCustomTitle(onlineHeader(page!=null));
        dialog=builder.create();
        rebuild();
    }

    void show(boolean onlySaved,Runnable onClose) {
        if(onlySaved && book.online!=null) {
            filter=SAVED;
            styleTabs();
            rebuild();
        }
        dialog.setOnDismissListener(d->{ stop(); onClose.run(); });
        dialog.show();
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
        if(saved) for(Item item:visible) {
            if(!status.readable(item.spine)) { saved=false; break; }
        }
        boolean retry="failed".equals(state) && latest.catalog.equals(book.online.catalog);
        download.setEnabled(!busy && !saved);
        download.setText(busy?latest.done+" / "+latest.total+" 章":saved?"已下载":retry?"重试下载":"下载新章");
        download.setTextColor(saved?Page.GREEN:Page.WHITE);
        download.setBackground(activity.fill(saved?Page.SOFT:Page.GREEN,14));
    }

    private void downloadNew() {
        if(status!=null && !status.currentFor(activity,book)) {
            activity.message("书架或目录已更新，请重新打开");
            return;
        }
        if(OfflineQueue.get(activity).enqueueUpdates(book)) waitingForDownload=true;
        else activity.message("暂无可下载的新章");
        taskChanged();
    }

    private void stop() {
        ++scanId;
        if(book.online!=null) OfflineQueue.get(activity).unlisten(listener);
        if(scan!=null) { scan.cancel(true); scan=null; }
        pending=null;
    }

    void dismiss() {
        stop();
        dialog.dismiss();
    }

    private View onlineHeader(boolean canRefresh) {
        LinearLayout header=activity.column(),head=activity.row(),tabs=activity.row();
        header.setPadding(activity.dp(16),activity.dp(8),activity.dp(16),activity.dp(10));
        activity.add(head,activity.label("目录",19,Page.INK,true),0,Page.AUTO,1);
        if(canRefresh) {
            TextView refresh=activity.label("刷新目录",14,Page.GREEN,true);
            refresh.setGravity(Gravity.CENTER);
            activity.action(refresh,null,()->{ dismiss(); activity.refreshCatalog(); });
            head.addView(refresh,activity.dp(80),activity.dp(46));
        }
        TextView check=activity.label("检查缓存",14,Page.GREEN,true);
        check.setGravity(Gravity.CENTER);
        activity.action(check,null,()->{
            dismiss();
            OfflinePanel.open(activity,book,selected.spine,choose);
        });
        head.addView(check,activity.dp(88),activity.dp(46));
        header.addView(head);
        allTab=tab(tabs,"全部章节",ALL);
        activity.gap(tabs,5);
        savedTab=tab(tabs,"只看已存",SAVED);
        activity.gap(tabs,5);
        newTab=tab(tabs,"只看新章",NEW);
        header.addView(tabs);
        activity.gap(header,10);
        LinearLayout actions=activity.row();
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
            if(pending!=null) update(pending);
            rebuild();
            styleTabs();
            int target=visible.indexOf(selected);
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
        visible.clear();
        int collapse=Integer.MAX_VALUE;
        for(Item item:all) {
            if(filter!=ALL) {
                if(!item.group && (filter==NEW?book.online.isNew(item.spine):
                        status!=null && status.readable(item.spine))) visible.add(item);
                continue;
            }
            if(item.depth>collapse) continue;
            visible.add(item);
            collapse=item.group && !item.open ? item.depth : Integer.MAX_VALUE;
        }
        notifyDataSetChanged();
    }
    @Override public int getCount() {return visible.size();}
    @Override public Item getItem(int index) {return visible.get(index);}
    @Override public long getItemId(int index) {return index;}
    @Override public View getView(int index,View recycled,ViewGroup parent) {
        Item item=getItem(index);
        LinearLayout row=(LinearLayout)recycled;
        if(row==null) {
            row=activity.row();
            TextView arrow=activity.label("",21,Page.GREEN,true);
            arrow.setGravity(Gravity.CENTER);
            row.addView(arrow,activity.dp(book.online!=null?54:44),activity.dp(50));
            TextView name=activity.label("",16,Page.INK,false);
            name.setPadding(0,activity.dp(9),activity.dp(12),activity.dp(9));
            name.setMinimumHeight(activity.dp(50));
            activity.add(row,name,0,Page.AUTO,1);
            if(book.online!=null) {
                arrow.setTextSize(12);
                arrow.setTextColor(Page.SUB);
                TextView badge=activity.label("",12,Page.SUB,true);
                badge.setPadding(0,0,activity.dp(16),0);
                row.addView(badge,Page.AUTO,Page.AUTO);
            }
        }
        row.setPadding(activity.dp(Math.min(5,item.depth)*12),0,0,0);
        row.setBackgroundColor(item==selected?Page.SOFT:Page.WHITE);
        TextView arrow=(TextView)row.getChildAt(0),name=(TextView)row.getChildAt(1);
        name.setText(item.title);
        name.setTextColor(item==selected?Page.GREEN:Page.INK);
        if(book.online!=null) {
            row.setTag(item);
            boolean unread=book.online.isNew(item.spine);
            arrow.setText(item.group?(item.open?"−":"＋"):String.valueOf(item.spine+1));
            arrow.setBackground(null);
            arrow.setTypeface(null,unread?android.graphics.Typeface.BOLD:android.graphics.Typeface.NORMAL);
            if(unread && filter!=NEW) arrow.setText("新章");
            arrow.setTextSize(item.group?19:12);
            arrow.setTextColor(unread || item.group?Page.GREEN:Page.SUB);
            if(item.group) {
                bindStatus((TextView)row.getChildAt(2),item);
                activity.action(row,(item.open?"折叠":"展开")+item.title,()->{
                    int top=((View)arrow.getParent()).getTop();
                    item.open=!item.open;
                    rebuild();
                    list.setSelectionFromTop(index,top);
                });
                return row;
            }
            row.setContentDescription(null);
            bindStatus((TextView)row.getChildAt(2),item);
            activity.action(row,null,()->{
                if(status!=null && !status.currentFor(activity,book)) {
                    activity.message("书架或目录已更新，请重新打开");
                    dismiss();
                    return;
                }
                dismiss();
                choose.jump(item.spine,item.fragment);
            });
            return row;
        }
        arrow.setVisibility(item.group?View.VISIBLE:View.INVISIBLE);
        arrow.setText(item.open?"−":"+");
        Runnable toggle=()->{
            int top=((View)arrow.getParent()).getTop();
            item.open=!item.open;
            rebuild();
            list.setSelectionFromTop(index,top);
        };
        activity.action(arrow,(item.open?"折叠":"展开")+item.title,toggle);
        activity.action(name,item.title,()->{
            if(item.spine<0) {
                if(item.group) toggle.run();
                else activity.message("这个目录项没有正文");
                return;
            }
            dialog.dismiss();
            choose.jump(item.spine,item.fragment);
        });
        return row;
    }
}
