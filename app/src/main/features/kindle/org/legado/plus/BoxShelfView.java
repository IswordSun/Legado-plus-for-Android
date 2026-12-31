// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.List;
import static org.legado.plus.Page.*;
import static org.legado.plus.BoxShelf.Access;

/** The query, filters and records stay in this screen, including while offline. */
final class BoxShelfView {
    private final BoxReadingActivity host;
    private final LinearLayout body;
    private final BoxShelf snapshot;
    private String query;
    private Access filter;
    private boolean wide, stale;
    private ListView list;

    BoxShelfView(BoxReadingActivity host, LinearLayout body, boolean wide, BoxShelf data, BoxShelfView previous) {
        this.host=host;
        this.body=body;
        this.wide=wide;
        snapshot=data;
        boolean same=previous!=null && previous.snapshot.owner.equals(data.owner);
        query=same?previous.query:"";
        filter=same?previous.filter:null;
    }

    void resize(boolean wide) {
        this.wide=wide;
        render(true);
    }

    void refreshFailed() {
        stale=true;
        host.info("未能刷新，仍显示上次读取的书架");
    }

    void search() {
        if(host.canUse(this)) host.searchDialog("搜索设备书架","书名、作者或章节",query,value->{
            if(!host.canUse(this)) return;
            query=value;
            render(false);
        });
    }

    void update(String url,Access state) {
        snapshot.update(url,state);
        render(true);
    }

    private void choice(LinearLayout tabs,Access key) {
        String title=key==null?"全部":key.label;
        TextView button=host.button(title,filter==key,()->{
            if(host.canUse(this) && filter!=key) {
                filter=key;
                render(false);
            }
        });
        button.setSelected(filter==key);
        button.setSingleLine();
        button.setPadding(host.dp(3),0,host.dp(3),0);
        button.setAutoSizeTextTypeUniformWithConfiguration(11,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        if(tabs.getChildCount()>0) host.gap(tabs,6);
        host.add(tabs,button,0,host.dp(wide?42:46),1);
    }

    void render(boolean preserve) {
        int first=preserve && list!=null?list.getFirstVisiblePosition():0;
        int offset=preserve && list!=null && list.getChildCount()>0?list.getChildAt(0).getTop():0;
        List<BoxShelf.Row> rows=BoxShelf.filter(snapshot.rows,filter,query);
        String count=rows.size()+" 本";
        if(filter!=null || !query.isEmpty()) count+=" / 共 "+snapshot.rows.size()+" 本";
        host.info(count+(stale?"  ·  上次读取":""));
        body.removeAllViews();
        LinearLayout tabs=host.row();
        choice(tabs,null);
        choice(tabs,Access.PHONE);
        choice(tabs,Access.DOWNLOAD);
        body.addView(tabs);
        if(!query.isEmpty()) {
            LinearLayout search=host.row();
            TextView key=host.line("「"+query+"」",14,GREEN,true);
            host.action(key,null,this::search);
            host.add(search,key,0,host.dp(44),1);
            TextView clear=host.button("清除搜索",false,()->{
                if(host.canUse(this)) { query=""; render(false); }
            });
            clear.setBackgroundColor(PAPER);
            search.addView(clear);
            if(wide) tabs.addView(search,new LinearLayout.LayoutParams(0,AUTO,2.4f));
            else body.addView(search);
        }
        String empty=snapshot.rows.isEmpty()?"设备书架为空":!query.isEmpty()?"没有匹配的书籍，试试其他关键词或筛选条件":
                filter==Access.PHONE?"手机上还没有这些书的原件":"没有可直接下载的原书";
        list=host.list(rows.size(),empty,i->{
            BoxShelf.Row row=rows.get(i);
            BoxShelf.Book book=row.book();
            return host.entry(book.name(),book.detail(),row.access().label,book.progress(),()->{
                if(host.canUse(this)) host.bookDetails(snapshot.owner,row);
            });
        });
        if(list!=null && preserve) list.setSelectionFromTop(Math.min(first,rows.size()-1),offset);
    }
}
