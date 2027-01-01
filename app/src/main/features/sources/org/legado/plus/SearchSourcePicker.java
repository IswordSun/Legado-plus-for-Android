// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.*;
import java.util.function.Consumer;
import org.legado.plus.Sources.Item;
import static org.legado.plus.Page.*;

/** The filter narrows the picker only. A tap selects one source and never sends a query. */
final class SearchSourcePicker extends BaseAdapter {
    static final class Filter {
        String text="";
        boolean saved;
    }
    private final Page p;
    private final List<Item> sources,matches=new ArrayList<>();
    private final String selected;
    private final Map<String,Integer> reviews;
    private final String owner;
    private final Filter filter;
    private final Consumer<Item> select;
    private ListView list;
    private TextView count,empty;

    SearchSourcePicker(Page page,String owner,List<Item> sources,String selected,Map<String,Integer> reviews,Filter filter,Consumer<Item> select) {
        this.reviews=reviews;
        this.p=page;
        this.owner=owner;
        this.sources=sources;
        this.selected=selected;
        this.filter=filter;
        this.select=select;
    }

    void show(LinearLayout screen,int pad) {
        LinearLayout body=p.column();
        body.setPadding(pad,0,pad,0);
        p.add(screen,body,FULL,0,1);
        LinearLayout field=p.row();
        field.setBackground(p.fill(SOFT,14));
        field.setPadding(p.dp(12),0,0,0);
        field.addView(new Glyph(p,"search",SUB,18),p.dp(18),p.dp(48));
        EditText input=new EditText(p);
        input.setBackground(null);
        input.setTextSize(16);
        input.setSingleLine();
        input.setTextColor(INK);
        input.setHintTextColor(SUB);
        input.setHint("搜索名称、网址或分组");
        input.setContentDescription(input.getHint());
        input.setPadding(p.dp(9),0,0,0);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
        input.setImeOptions(EditorInfo.IME_ACTION_DONE|EditorInfo.IME_FLAG_NO_EXTRACT_UI|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setText(filter.text);
        input.setSelection(input.length());
        p.add(field,input,0,p.dp(48),1);
        TextView clear=p.line("清空",14,GREEN,true);
        clear.setGravity(Gravity.CENTER);
        clear.setVisibility(input.length()==0?View.GONE:View.VISIBLE);
        field.addView(clear,p.dp(56),p.dp(48));
        p.action(clear,"清空筛选词",()->input.setText(""));
        body.addView(field,FULL,AUTO);
        LinearLayout bar=p.row();
        count=p.line("",13,SUB,false);
        p.add(bar,count,0,AUTO,1);
        CheckBox saved=new CheckBox(p);
        saved.setText("仅看已保存登录");
        saved.setTextColor(GREEN);
        saved.setTextSize(14);
        saved.setChecked(filter.saved);
        saved.setMinimumHeight(p.dp(48));
        bar.addView(saved);
        body.addView(bar,FULL,AUTO);
        p.rule(body);
        list=new ListView(p);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        empty=p.label("",15,SUB,false);
        empty.setPadding(0,p.dp(24),0,0);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(empty,FULL,AUTO);
        list.setEmptyView(empty);
        list.setAdapter(this);
        p.add(body,list,FULL,0,1);
        saved.setOnCheckedChangeListener((v,on)->{ filter.saved=on; refresh(); });
        input.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int a,int b,int c) {}
            public void onTextChanged(CharSequence s,int a,int b,int c) {}
            public void afterTextChanged(Editable text) {
                filter.text=text.toString();
                clear.setVisibility(text.length()==0?View.GONE:View.VISIBLE);
                refresh();
            }
        });
        refresh();
    }

    private void refresh() {
        matches.clear();
        String q=filter.text.trim().toLowerCase(Locale.ROOT);
        if(!filter.saved && q.isEmpty()) matches.add(null);
        int start=matches.size();
        for(Item item:sources) {
            if(item.matches(q) && (!filter.saved || SourceSessions.saved(p,owner,item))) matches.add(item);
        }
        count.setText((matches.size()-start)+" 个可用书源");
        empty.setText(filter.saved && q.isEmpty()?"暂无已保存登录的可用书源":"没有符合条件的书源");
        notifyDataSetChanged();
        list.setSelection(0);
    }
    public int getCount() { return matches.size(); }
    public Item getItem(int i) { return matches.get(i); }
    public long getItemId(int i) { return i; }
    public View getView(int i,View old,ViewGroup parent) {
        Row row=old instanceof Row r?r:new Row();
        row.bind(getItem(i));
        return row;
    }

    private final class Row extends LinearLayout {
        final TextView name=p.line("",16,INK,true),site=p.line("",13,SUB,false);
        final SourceReviews.Badges badges=new SourceReviews.Badges(p);
        final TextView saved=p.line("已保存登录",12,GREEN,false),current=p.line("当前",13,GREEN,true);
        Item item;
        Row() {
            super(p);
            setOrientation(VERTICAL);
            setPadding(p.dp(12),p.dp(12),p.dp(12),p.dp(12));
            LinearLayout title=p.row();
            p.add(title,name,0,AUTO,1);
            title.addView(saved);
            current.setPadding(p.dp(10),0,0,0);
            title.addView(current);
            addView(title,FULL,AUTO);
            p.gap(this,5);
            LinearLayout meta=p.row();
            meta.addView(badges);
            p.add(meta,site,0,AUTO,1);
            addView(meta,FULL,AUTO);
            p.action(this,null,()->select.accept(item));
        }
        void bind(Item value) {
            item=value;
            badges.bind(item==null?0:reviews.getOrDefault(item.url,0));
            name.setText(item==null?"全部书源":item.name);
            site.setText(item==null?"搜索所有已启用的书源":SourceManager.site(item)
                    +(item.group.isEmpty()?"":"  ·  "+item.group));
            saved.setVisibility(item!=null && SourceSessions.saved(p,owner,item)?VISIBLE:GONE);
            boolean chosen=(item==null?SearchScope.ALL:item.version).equals(selected);
            current.setVisibility(chosen?VISIBLE:GONE);
            setBackground(chosen?p.fill(SOFT,14):null);
        }
    }
}
