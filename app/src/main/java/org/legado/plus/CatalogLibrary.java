// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.SharedPreferences;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.*;
import java.util.concurrent.Executor;
import static org.legado.plus.Page.*;

/** A local view of originals that still exist on the shelf. Never opens a website. */
final class CatalogLibrary {
    private static final String[] SITES={"全部","Z-Library","Kmoe"};
    private final CatalogActivity page;
    private final SharedPreferences prefs;
    private final String owner;
    private final Executor io;
    private final EditText search;
    private final TextView count;
    private final TextView[] filters=new TextView[SITES.length];
    private final ListView list;
    private final Rows adapter=new Rows();
    private List<CatalogHistory.Entry> entries=List.of();
    private final List<CatalogHistory.Entry> shown=new ArrayList<>();
    private int filter,version;
    private boolean loaded;

    CatalogLibrary(CatalogActivity page,LinearLayout body,SharedPreferences prefs,String owner,Executor io) {
        this.page=page;
        this.prefs=prefs;
        this.owner=owner;
        this.io=io;
        int pad=page.dp(18);
        LinearLayout head=page.row();
        head.setPadding(page.dp(5),page.dp(5),pad,page.dp(5));
        page.tool(head,"back","返回",page::finish);
        page.add(head,page.line("站点下载记录",20,INK,true),0,AUTO,1);
        body.addView(head);
        LinearLayout tools=page.column();
        tools.setPadding(pad,page.dp(4),pad,page.dp(8));
        body.addView(tools);
        search=new EditText(page);
        search.setSingleLine();
        search.setSaveEnabled(false);
        search.setTextSize(15);
        search.setTextColor(INK);
        search.setHintTextColor(SUB);
        search.setHint("搜索书名或作者");
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setPadding(page.dp(14),page.dp(10),page.dp(14),page.dp(10));
        search.setMinHeight(page.dp(46));
        search.setBackground(page.fill(SOFT,14));
        tools.addView(search);
        page.gap(tools,12);
        LinearLayout tabs=page.row();
        tools.addView(tabs);
        for(int i=0;i<SITES.length;i++) {
            int index=i;
            if(i>0) page.gap(tabs,8);
            TextView item=filters[i]=page.button(SITES[i],false,()->{
                filter=index;
                hideKeyboard();
                apply(true);
            });
            item.setPadding(page.dp(2),0,page.dp(2),0);
            page.add(tabs,item,0,AUTO,1);
        }
        page.gap(tools,12);
        count=page.label("正在检查本机文件…",13,SUB,false);
        tools.addView(count);
        list=new ListView(page);
        list.setDivider(new android.graphics.drawable.ColorDrawable(LINE));
        list.setDividerHeight(1);
        list.setPadding(pad,0,pad,0);
        list.setAdapter(adapter);
        page.add(body,list,FULL,0,1);
        list.setOnItemClickListener((parent,view,i,id)->{
            hideKeyboard();
            page.readSelected(owner,shown.get(i).book().id,false);
        });
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(Editable s) { apply(true); }
        });
        apply(true);
    }

    private void hideKeyboard() {
        page.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(),0);
        search.clearFocus();
    }

    void pause() { version++; }

    void refresh() {
        if(!owner.equals(DavAccount.get(page).id)) { page.finish(); return; }
        int current=++version;
        io.execute(()->{
            var results=CatalogHistory.recent(page,prefs,owner);
            page.runOnUiThread(()->{
                if(current!=version || page.isDestroyed() || page.isFinishing()) return;
                if(!owner.equals(DavAccount.get(page).id)) { page.finish(); return; }
                entries=results;
                loaded=true;
                apply(false);
            });
        });
    }

    private void apply(boolean reset) {
        int first=list.getFirstVisiblePosition();
        int offset=list.getChildCount()==0?0:list.getChildAt(0).getTop();
        if(reset) for(int i=0;i<filters.length;i++) {
            TextView item=filters[i];
            item.setSelected(i==filter);
            item.setBackground(page.fill(i==filter?GREEN:SOFT,14));
            item.setTextColor(i==filter?WHITE:GREEN);
        }
        if(!loaded) return;
        String term=search.getText().toString().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        Set<String> ids=new HashSet<>();
        for(var entry:entries) {
            if(filter!=0 && filter!=(entry.comics()?2:1)) continue;
            var book=entry.book();
            if(!ids.add(book.id)) continue;
            if(term.isEmpty() || book.title.toLowerCase(Locale.ROOT).contains(term)
                    || book.author.toLowerCase(Locale.ROOT).contains(term)) shown.add(entry);
        }
        count.setText(shown.isEmpty()?(term.isEmpty()?"本机暂无可阅读的下载记录":"没有匹配的书籍"):
                "本机可读 "+shown.size()+" 本 · 最近下载在前");
        adapter.notifyDataSetChanged();
        if(reset) list.setSelection(0);
        else if(first<shown.size()) list.setSelectionFromTop(first,offset);
    }

    private final class Rows extends BaseAdapter {
        public int getCount() { return shown.size(); }
        public CatalogHistory.Entry getItem(int i) { return shown.get(i); }
        public long getItemId(int i) { return i; }
        public View getView(int i,View recycled,ViewGroup parent) {
            var entry=getItem(i);
            var book=entry.book();
            LinearLayout row=page.row();
            row.setPadding(0,page.dp(12),0,page.dp(12));
            FrameLayout cover=new FrameLayout(page);
            Art art=new Art(page,book.title);
            art.setBackground(page.fill(WHITE,4));
            art.setClipToOutline(true);
            cover.addView(art,FULL,FULL);
            CloudCovers.bind(page,book,cover);
            row.addView(cover,page.dp(58),page.dp(80));
            page.gap(row,14);
            LinearLayout info=page.column();
            TextView title=page.label(book.title,16,INK,true);
            title.setMaxLines(2);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            info.addView(title);
            page.gap(info,4);
            String progress=book.percent>0 && book.percent<100?"已读 "+book.percent+"%":ShelfView.state(book);
            info.addView(page.line((entry.comics()?"Kmoe":"Z-Library")+" · "+
                    book.format.toUpperCase(Locale.ROOT)+" · "+progress,13,GREEN,false));
            if(!book.author.isEmpty()) {
                page.gap(info,4);
                info.addView(page.line(book.author,13,SUB,false));
            }
            page.add(row,info,0,AUTO,1);
            row.addView(new Glyph(page,"next",SUB,16),page.dp(20),page.dp(28));
            return row;
        }
    }
}
