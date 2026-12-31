// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.util.List;
import java.util.Locale;
import org.legado.plus.Books.Book;
import static org.legado.plus.Page.*;

/** One scope for the grid, list, search and multi-select. Never persist search text. */
final class ShelfView {
    private static final String[] TYPES={"全部","本地","在线","云端"};
    private static final String[] STATES={"全部","未读","在读","读完"};
    private final HomeActivity page;
    private String account;
    private SharedPreferences prefs;
    private int type,state;
    private String query="",needle="";

    ShelfView(HomeActivity page,Bundle saved) {
        this.page=page;
        reload();
        if(saved!=null && account.equals(saved.getString("shelfAccount")))
            query(saved.getString("shelfQuery",""));
    }
    void save(Bundle out) { out.putString("shelfQuery",query); }
    void reload() {
        String owner=DavAccount.get(page).id;
        if(owner.equals(account)) return;
        account=owner;
        prefs=page.getSharedPreferences("shelf-filters-"+owner,0);
        type=valid(prefs.getInt("type",0),TYPES);
        state=valid(prefs.getInt("state",0),STATES);
        query("");
    }
    private static int valid(int n,String[] choices) { return n>=0 && n<choices.length?n:0; }
    private void query(String text) {
        query=GroupData.trim(text);
        needle=query.toLowerCase(Locale.ROOT);
    }
    private boolean current(String owner) {
        return !page.isDestroyed() && !page.isFinishing() && owner.equals(DavAccount.get(page).id);
    }
    private void apply(int t,int s) {
        type=t;
        state=s;
        prefs.edit().putInt("type",type).putInt("state",state).apply();
    }
    void clear() {
        query("");
        if(type!=0 || state!=0) apply(0,0);
    }
    boolean active() { return type!=0 || state!=0 || !needle.isEmpty(); }
    private static int typeIndex(Book b) {
        return b.cloud || b.temporary?3:b.online!=null?2:1;
    }
    private static int stateIndex(Book b) {
        if(b.cloudState==3) return 2;
        if((b.cloud?b.cloudState==2:b.percent==100) && SerialUpdates.count(b)==0) return 3;
        return b.cloudState!=0 || b.displayOpened>0 || b.percent>0 || b.chapter>0?2:1;
    }
    static String type(Book b) { return TYPES[typeIndex(b)]; }
    static String state(Book b) { return STATES[stateIndex(b)]; }
    static String description(Book book) {
        String from=book.online!=null && !book.online.sourceName.isEmpty()?book.online.sourceName:type(book);
        String status=state(book);
        if(book.cloudState==3) status="进度待确认";
        else if(book.percent>0 && book.percent<100) status="已读 "+book.percent+"%";
        return (book.author.isEmpty()?"":book.author+"  ·  ")+from+"  ·  "+status;
    }
    private static boolean matches(Book b,String part) {
        return part.isEmpty() || b.title.toLowerCase(Locale.ROOT).contains(part) ||
                b.author.toLowerCase(Locale.ROOT).contains(part);
    }
    boolean accepts(Book b,boolean useQuery) {
        return (type==0 || type==typeIndex(b)) && (state==0 || state==stateIndex(b))
                && (!useQuery || matches(b,needle));
    }
    void summary(LinearLayout head) {
        LinearLayout row=page.row();
        StringBuilder label=new StringBuilder();
        if(type!=0) label.append(TYPES[type]);
        if(state!=0) {
            if(label.length()>0) label.append(" · ");
            label.append(STATES[state]);
        }
        if(!query.isEmpty()) {
            if(label.length()>0) label.append(" · ");
            label.append("“").append(query).append("”");
        }
        row.setBackground(page.fill(SOFT,14));
        row.setPadding(page.dp(14),0,0,0);
        page.add(row,page.line(label.toString(),14,GREEN,true),0,AUTO,1);
        row.addView(page.button("清除筛选",false,()->{ clear();page.shelfChanged(true); }));
        head.addView(row,FULL,AUTO);
        page.gap(head,12);
    }
    private void choices(LinearLayout box,String label,String[] names,int[] selected,int axis) {
        box.addView(page.label(label,14,SUB,true));
        page.gap(box,8);
        LinearLayout row=page.row();
        TextView[] buttons=new TextView[names.length];
        Runnable update=()->{
            for(int i=0;i<buttons.length;i++) {
                boolean on=selected[axis]==i;
                buttons[i].setSelected(on);
                buttons[i].setTextColor(on?WHITE:GREEN);
                buttons[i].setBackground(page.fill(on?GREEN:SOFT,12));
            }
        };
        for(int i=0;i<names.length;i++) {
            int index=i;
            if(i>0) page.gap(row,5);
            TextView button=buttons[i]=page.label(names[i],15,GREEN,true);
            button.setGravity(Gravity.CENTER);
            button.setMinHeight(page.dp(48));
            page.action(button,label+names[i],()->{ selected[axis]=index;update.run(); });
            page.add(row,button,0,AUTO,1);
        }
        update.run();
        box.addView(row,FULL,AUTO);
    }
    void filters() {
        String owner=account;
        int[] selected={type,state};
        LinearLayout box=page.column();
        box.setPadding(page.dp(18),page.dp(14),page.dp(18),page.dp(6));
        choices(box,"类型",TYPES,selected,0);
        page.gap(box,18);
        choices(box,"状态",STATES,selected,1);
        ScrollView scroll=new ScrollView(page);
        scroll.addView(box,FULL,AUTO);
        new AlertDialog.Builder(page).setTitle("筛选书架").setView(scroll)
                .setNegativeButton("取消",null)
                .setNeutralButton("重置",(d,i)->{
                    if(current(owner)) { clear();page.shelfChanged(true); }
                }).setPositiveButton("应用",(d,i)->{
                    if(current(owner)) { apply(selected[0],selected[1]);page.shelfChanged(true); }
                }).show();
    }
    void search(List<Book> scope) {
        String owner=account;
        EditText input=new EditText(page);
        input.setSingleLine();
        input.setHint("输入书名或作者");
        input.setPadding(page.dp(20),page.dp(18),page.dp(20),page.dp(10));
        ArrayAdapter<Book> hits=new ArrayAdapter<Book>(page,android.R.layout.simple_list_item_2) {
            @Override public View getView(int pos,View recycled,ViewGroup parent) {
                View row=recycled!=null?recycled:page.getLayoutInflater().inflate(android.R.layout.simple_list_item_2,parent,false);
                Book book=getItem(pos);
                TextView title=row.findViewById(android.R.id.text1);
                TextView info=row.findViewById(android.R.id.text2);
                title.setText(book.title);
                info.setText(description(book));
                return row;
            }
        };
        hits.setNotifyOnChange(false);
        hits.addAll(scope);
        AlertDialog dialog=new AlertDialog.Builder(page).setCustomTitle(input)
            .setAdapter(hits,(d,i)->{
                if(current(owner)) page.openFromSearch(hits.getItem(i));
            }).setNegativeButton("取消",null).setPositiveButton("在书架显示",(d,i)->{
                if(current(owner)) { query(input.getText().toString());page.shelfChanged(true); }
            }).create();
        input.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(Editable s) {
                String part=GroupData.trim(s.toString()).toLowerCase(Locale.ROOT);
                hits.setNotifyOnChange(false);
                hits.clear();
                for(Book b:scope) if(matches(b,part)) hits.add(b);
                hits.notifyDataSetChanged();
                Button show=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                show.setText(hits.isEmpty()?"没有符合条件的书":"在书架显示（"+hits.getCount()+"）");
                show.setEnabled(!hits.isEmpty());
            }
        });
        dialog.show();
        input.setText(query);
        input.setSelection(input.length());
        input.requestFocus();
    }
}
