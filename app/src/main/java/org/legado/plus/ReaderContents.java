// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    private final Page activity;
    private final Item selected;
    private final ListView list;
    private final AlertDialog dialog;
    private final Choose choose;

    ReaderContents(Page activity,Books.Book book,List<String> titles,int[] depths,JSONArray navigation,
                   int spine,TxtPosition page,JSONObject data,int offset,Choose choose) {
        this.activity=activity;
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
            for(int i=0;i<titles.size();i++) {
                Item item=new Item();
                item.spine=i;
                item.title=titles.get(i);
                item.fragment="";
                item.depth=depths!=null && i<depths.length?Math.max(0,depths[i]):0;
                all.add(item);
            }
            active=spine;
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
        dialog=new AlertDialog.Builder(activity).setTitle("目录").setView(list)
                .setNegativeButton("关闭",null).create();
        rebuild();
    }

    void show() {
        dialog.show();
        list.setSelection(Math.max(0,visible.indexOf(selected)-2));
    }
    private void rebuild() {
        visible.clear();
        int collapse=Integer.MAX_VALUE;
        for(Item item:all) {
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
            row.addView(arrow,activity.dp(44),activity.dp(50));
            TextView name=activity.label("",16,Page.INK,false);
            name.setPadding(0,activity.dp(9),activity.dp(12),activity.dp(9));
            name.setMinimumHeight(activity.dp(50));
            activity.add(row,name,0,Page.AUTO,1);
        }
        row.setPadding(activity.dp(Math.min(5,item.depth)*12),0,0,0);
        row.setBackgroundColor(item==selected?Page.SOFT:Page.WHITE);
        TextView arrow=(TextView)row.getChildAt(0),name=(TextView)row.getChildAt(1);
        arrow.setVisibility(item.group?View.VISIBLE:View.INVISIBLE);
        arrow.setText(item.open?"−":"+");
        Runnable toggle=()->{
            int top=((View)arrow.getParent()).getTop();
            item.open=!item.open;
            rebuild();
            list.setSelectionFromTop(index,top);
        };
        activity.action(arrow,(item.open?"折叠":"展开")+item.title,toggle);
        name.setText(item.title);
        name.setTextColor(item==selected?Page.GREEN:Page.INK);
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
