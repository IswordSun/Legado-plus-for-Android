// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.legado.plus.ResourceSync.Item;
import org.legado.plus.ResourceSync.Kind;

public final class ReadingResourcesActivity extends Page {
    private final List<Item> entries=new ArrayList<>();
    static final String EXTRA_KIND="resourceKind";
    private TextView status,refresh;
    private DavAccount account;
    private Kind kind;
    private boolean busy;
    private String pending="";
    private ListView list;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        account=DavAccount.get(this);
        String key=getIntent().getStringExtra(EXTRA_KIND);
        for(Kind candidate:Kind.values()) if(candidate.key.equals(key)) kind=candidate;
        if(account.id.isEmpty() || kind==null || !kind.enabled(account)) { finish(); return; }
        LinearLayout root=root(),top=row();
        top.setPadding(dp(8),dp(5),dp(16),dp(5));
        tool(top,"back","返回",this::finish);
        add(top,line("云端"+kind.title,20,INK,true),0,AUTO,1);
        refresh=button("刷新",false,()->load(null));
        top.addView(refresh);
        root.addView(top,FULL,AUTO);
        rule(root);
        status=label("",14,SUB,false);
        status.setPadding(dp(20),dp(14),dp(20),dp(14));
        root.addView(status,FULL,AUTO);
        list=new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        add(root,list,FULL,0,1);
        load(null);
    }
    private void load(Item requested) {
        if(busy) return;
        busy=true;
        pending=requested==null?"":requested.id();
        refresh.setEnabled(false);
        status.setTextColor(SUB);
        status.setText(requested==null?"正在读取云端清单…":"正在下载并校验「"+requested.name()+"」…");
        adapter.notifyDataSetChanged();
        Context app=getApplicationContext();
        ResourceSync.IO.execute(()->{
            try {
                ResourceSync sync=new ResourceSync(app,account);
                if(requested!=null) sync.download(kind,requested.id());
                List<Item> items=requested==null?sync.list(kind):null;
                runOnUiThread(()->complete(items,requested,null));
            } catch(Exception error) {
                runOnUiThread(()->complete(null,requested,Sync.failure(error)));
            }
        });
    }
    private void complete(List<Item> items,Item installed,String error) {
        if(isFinishing() || isDestroyed()) return;
        busy=false;
        pending="";
        refresh.setEnabled(true);
        status.setTextColor(error==null?SUB:ERROR);
        if(error!=null) status.setText(error);
        else if(installed!=null) {
            int i=entries.indexOf(installed);
            if(i>=0) entries.set(i,new Item(kind,installed.id(),installed.name(),installed.format(),installed.bytes(),true));
            status.setText(kind==Kind.FONT?"已下载，可在阅读排版中选择字体":"已下载，可在「词典与生词本」中管理");
        } else {
            entries.clear();
            entries.addAll(items);
            status.setText(items.isEmpty()?"云端暂无"+kind.title+"，请在原设备开启对应同步。":
                    "共 "+items.size()+" 项，选择需要的文件下载到本机。");
        }
        adapter.notifyDataSetChanged();
    }
    private final BaseAdapter adapter=new BaseAdapter() {
        public int getCount() { return entries.size(); }
        public Item getItem(int index) { return entries.get(index); }
        public long getItemId(int index) { return index; }
        public View getView(int index,View old,ViewGroup parent) {
            Item item=getItem(index);
            LinearLayout outer=column(),row=row(),title=column();
            outer.setPadding(dp(18),0,dp(18),dp(10));
            row.setBackground(fill(WHITE,15));
            row.setPadding(dp(14),dp(10),dp(10),dp(10));
            title.addView(label(item.name(),16,INK,true));
            gap(title,5);
            String size=android.text.format.Formatter.formatFileSize(ReadingResourcesActivity.this,item.bytes());
            title.addView(line((kind==Kind.FONT?item.format().toUpperCase(Locale.ROOT):"离线词典")+" · "+size,13,SUB,false));
            add(row,title,0,AUTO,1);
            gap(row,10);
            String caption=item.installed()?"已下载":item.id().equals(pending)?"下载中":"下载";
            TextView action=button(caption,!item.installed(),()->load(item));
            action.setContentDescription(caption+" "+item.name());
            action.setEnabled(!busy && !item.installed());
            row.addView(action);
            outer.addView(row,FULL,AUTO);
            return outer;
        }
    };
}
