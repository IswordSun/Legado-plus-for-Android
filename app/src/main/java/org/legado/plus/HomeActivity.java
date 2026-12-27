package org.legado.plus;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.legado.plus.Books.Book;

public final class HomeActivity extends Page {
    private static final String[] TABS={"书架","发现","Kindle","我的"};
    private static final int PICK=2, ASSIST=3;
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private Books books;
    private List<Book> items;
    private SharedPreferences prefs;
    private BoxDiscovery devices;
    private LinearLayout root,body;
    private ListView shelf;
    private int tab, pad, first, offset;
    private boolean loading;
    private boolean active;
    private final SharedPreferences.OnSharedPreferenceChangeListener updates=(prefs,key)->{
        if(active && !loading) scheduleRefresh();
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        root=root();
        prefs=getSharedPreferences("home",MODE_PRIVATE);
        books=new Books(this);
        Sync.start(books);
        devices=new BoxDiscovery(this);
        if(state!=null) {
            tab=state.getInt("tab");
            first=state.getInt("first");
            offset=state.getInt("offset");
        }
        pad=dp(getResources().getConfiguration().screenWidthDp<360 ? 16:21);
        if(!prefs.getBoolean("seeded",false)) {
            TextView welcome=label("正在准备书架…",17,GREEN,false);
            welcome.setGravity(Gravity.CENTER);
            root.addView(welcome,FULL,FULL);
            load(()->{
                for(int i=Stories.TITLES.length-1;i>0;i--) Stories.add(this,books,i);
                prefs.edit().putBoolean("seeded",true).apply();
                return null;
            },false);
        }
        if(state==null) Entry.launch(this,getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Entry.launch(this,intent);
    }
    private boolean repaint;
    private void scheduleRefresh() {
        if(repaint) return;
        repaint=true;
        root.post(()->{
            repaint=false;
            if(active && !loading) { remember(); refresh(); }
        });
    }
    private final Runnable periodic=()->{ if(active) Sync.request(this); };
    private final SharedPreferences.OnSharedPreferenceChangeListener synced=(p,key)->{
        if(active && "refresh".equals(key)) {
            root.removeCallbacks(periodic);
            root.postDelayed(periodic,Sync.nextDelay());
            if(!loading) scheduleRefresh();
        }
    };
    private final android.net.ConnectivityManager.NetworkCallback network=new android.net.ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(android.net.Network network) { Sync.request(HomeActivity.this); }
    };
    private boolean listening;
    @Override protected void onResume() {
        super.onResume();
        active=true;
        books.observe(updates,true);
        DavAccount.prefs(this).registerOnSharedPreferenceChangeListener(synced);
        try {
            getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(network);
            listening=true;
        } catch(RuntimeException unavailable) { listening=false; }
        Sync.request(this);
        if(!loading) refresh();
    }
    private void remember() {
        if(shelf!=null && shelf.getChildCount()>0) {
            first=shelf.getFirstVisiblePosition();
            offset=shelf.getChildAt(0).getTop();
        }
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        remember();
        out.putInt("tab",tab);
        out.putInt("first",first);
        out.putInt("offset",offset);
        super.onSaveInstanceState(out);
    }
    @Override protected void onPause() {
        active=false;
        root.removeCallbacks(periodic);
        books.observe(updates,false);
        DavAccount.prefs(this).unregisterOnSharedPreferenceChangeListener(synced);
        if(listening) {
            getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(network);
            listening=false;
        }
        remember();
        devices.stop();
        super.onPause();
    }
    @Override public void onBackPressed() {
        if(tab!=0) select(0); else super.onBackPressed();
    }

    private void select(int index) {
        if(tab==index && shelf!=null) {
            shelf.setSelection(0);
            return;
        }
        remember();
        devices.stop();
        tab=index;
        refresh();
    }

    private void refresh() {
        shelf=null;
        items=CloudShelf.visible(this,books.list());
        root.removeAllViews();
        LinearLayout top=row();
        top.setPadding(pad,0,pad-dp(9),0);
        if(tab==0) {
            ImageView mark=new ImageView(this);
            mark.setImageResource(org.legado.companion.R.drawable.book);
            top.addView(mark,dp(29),dp(29));
            gap(top,9);
        }
        TextView title=line(tab==0 ? "开源阅读plus" : TABS[tab],tab==0?21:25,INK,true);
        title.setLetterSpacing(.025f);
        add(top,title,0,AUTO,1);
        if(tab==0) {
            tool(top,"search","搜索书架",this::search);
            tool(top,"plus","导入书籍",this::pick);
        }
        top.setMinimumHeight(dp(57));
        root.addView(top,FULL,AUTO);
        if(tab==0) library();
        else {
            ScrollView scroll=new ScrollView(this);
            body=column();
            body.setPadding(pad,dp(9),pad,dp(25));
            scroll.addView(body,FULL,AUTO);
            add(root,scroll,FULL,0,1);
            if(tab==1) discover();
            if(tab==2) kindle();
            if(tab==3) profile();
        }
        rule(root);
        LinearLayout bar=row();
        bar.setPadding(dp(4),dp(5),dp(4),dp(6));
        for(int i=0;i<TABS.length;i++) {
            int idx=i, color=tab==i ? GREEN : SUB;
            LinearLayout btn=column();
            btn.setGravity(Gravity.CENTER);
            FrameLayout spot=new FrameLayout(this);
            if(i==tab) spot.setBackground(fill(0xffdcece2,18));
            spot.addView(new Glyph(this,TABS[i],color,23));
            btn.addView(spot,dp(54),dp(32));
            gap(btn,2);
            TextView t=line(TABS[i],12,color,tab==i);
            t.setGravity(Gravity.CENTER);
            btn.addView(t,AUTO,AUTO);
            btn.setSelected(tab==i);
            action(btn,TABS[i],()->select(idx));
            add(bar,btn,0,AUTO,1);
        }
        root.addView(bar,FULL,AUTO);
    }

    private void library() {
        boolean rows=prefs.getBoolean("rows",false);
        boolean alpha=prefs.getBoolean("titleSort",false);
        if(alpha) {
            java.text.Collator collator=java.text.Collator.getInstance(Locale.CHINA);
            items.sort((a,b)->collator.compare(a.title,b.title));
        } else {
            boolean shared=!DavAccount.get(this).id.isEmpty();
            items.sort((a,b)->{
                boolean sampleA=Stories.index(a.id)>=0,sampleB=Stories.index(b.id)>=0;
                if(sampleA!=sampleB) return sampleA?1:-1;
                if(shared && !sampleA) return Long.compare(b.lastOpened,a.lastOpened);
                return a.opened==b.opened?a.id.compareTo(b.id):Long.compare(b.opened,a.opened);
            });
        }
        shelf=new ListView(this);
        shelf.setDivider(null);
        shelf.setSelector(android.R.color.transparent);
        shelf.setVerticalScrollBarEnabled(false);
        LinearLayout head=column();
        head.setPadding(pad,dp(3),pad,0);
        head.addView(featured());
        gap(head,5);
        LinearLayout strip=row();
        strip.addView(line("我的书架",18,INK,true));
        gap(strip,7);
        add(strip,line(String.valueOf(items.size()),14,SUB,false),0,AUTO,1);
        LinearLayout order=row();
        order.addView(new Glyph(this,"sort",SUB,17),dp(23),dp(46));
        order.addView(line(alpha?"书名":"最近",13,SUB,false));
        action(order,"书架排序",()->{
            new AlertDialog.Builder(this).setTitle("书架排序")
                .setSingleChoiceItems(new String[]{"最近阅读","书名"},alpha?1:0,(d,w)->{
                    prefs.edit().putBoolean("titleSort",w==1).apply();
                    first=offset=0;
                    refresh();
                    d.dismiss();
                }).show();
        });
        strip.addView(order);
        gap(strip,4);
        tool(strip,rows?"grid":"rows",rows?"封面视图":"列表视图",()->{
            prefs.edit().putBoolean("rows",!rows).apply();
            first=offset=0;
            refresh();
        });
        strip.setPadding(0,0,0,dp(3));
        head.addView(strip);
        if(items.isEmpty()) {
            gap(head,24);
            head.addView(label("书架上还没有书",18,INK,true));
            gap(head,9);
            head.addView(label("从发现挑一篇短文，或从手机导入书籍。",15,SUB,false));
            gap(head,18);
            head.addView(button("导入书籍",true,this::pick));
        }
        shelf.addHeaderView(head,null,false);
        int width=getResources().getConfiguration().screenWidthDp;
        int cols=rows?1:Math.max(2,Math.min(7,(width-12)/109));
        shelf.setAdapter(new BaseAdapter() {
            public int getCount() { return (items.size()+cols-1)/cols; }
            public Object getItem(int i) { return items.get(i*cols); }
            public long getItemId(int i) { return i; }
            public boolean isEnabled(int i) { return false; }
            public boolean areAllItemsEnabled() { return false; }
            public View getView(int position,View recycled,ViewGroup parent) {
                if(recycled!=null && Integer.valueOf(position).equals(recycled.getTag())) return recycled;
                LinearLayout line=row();
                line.setTag(position);
                line.setPadding(pad,0,pad,dp(12));
                for(int col=0;col<cols;col++) {
                    int i=position*cols+col;
                    if(col>0) gap(line,17);
                    View entry=i>=items.size()?new Space(HomeActivity.this):bookCell(items.get(i),rows);
                    add(line,entry,0,AUTO,1);
                }
                return line;
            }
        });
        add(root,shelf,FULL,0,1);
        shelf.setSelectionFromTop(first,offset);
    }

    private Book byId(String id) {
        for(Book b:items) if(b.id.equals(id)) return b;
        return null;
    }

    private View featured() {
        Book b=byId(prefs.getString("last",""));
        boolean fresh=b==null;
        FrameLayout box=new FrameLayout(this) {
            @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
                super.onLayout(changed,l,t,r,b);
                // ListView initially measures a scrolling header with unconstrained height.
                getChildAt(0).layout(0,0,r-l,b-t);
            }
        };
        box.setBackground(fill(SOFT,19));
        box.setClipToOutline(true);
        box.addView(Art.coast(this),FULL,FULL);
        LinearLayout copy=column();
        int width=getResources().getConfiguration().screenWidthDp;
        copy.setPadding(dp(19),dp(13),0,dp(13));
        TextView caption=line(fresh?"今日试读":"上次阅读",12,GREEN,true);
        caption.setLetterSpacing(.13f);
        copy.addView(caption);
        gap(copy,4);
        TextView name=line(fresh?Stories.TITLES[0]:b.title,25,INK,true);
        name.setTypeface(Typeface.create("serif",Typeface.BOLD));
        copy.addView(name,FULL,AUTO);
        gap(copy,4);
        String progress=fresh ? "第一章  潮汐邮局" : (b.rich ? b.format.toUpperCase(Locale.ROOT) : "第 "+(b.chapter+1)+" 章")+"  ·  已读 "+b.percent+"%";
        if(!fresh && (b.cloud || b.temporary)) progress="云端 · 点击继续阅读";
        copy.addView(line(progress,13,0xff385e51,false),FULL,AUTO);
        gap(copy,12);
        LinearLayout read=row();
        read.setPadding(dp(15),dp(8),dp(12),dp(8));
        read.setBackground(fill(GREEN,22));
        read.addView(line(fresh?"开始阅读":"继续阅读",14,WHITE,true));
        gap(read,7);
        read.addView(new Glyph(this,"go",WHITE,17),dp(18),dp(18));
        copy.addView(read,AUTO,AUTO);
        box.addView(copy,new FrameLayout.LayoutParams(dp((int)(width*.49f)),AUTO,Gravity.CENTER_VERTICAL));
        action(box,null,()->{ if(fresh) openStory(0); else open(b); });
        return box;
    }

    private View bookCell(Book b,boolean rows) {
        int idx=Stories.index(b.id);
        LinearLayout layout=rows?row():column();
        Art cover=new Art(this,idx,b.title);
        cover.setBackground(fill(WHITE,4));
        cover.setElevation(dp(2));
        cover.setClipToOutline(true);
        FrameLayout tile=new FrameLayout(this);
        tile.addView(cover,FULL,rows?FULL:AUTO);
        CloudCovers.bind(this,b,tile);
        boolean remote=b.temporary || b.cloud;
        if(remote || b.kindle) {
            TextView badge=label(remote?"云端":"本地",11,remote?WHITE:INK,true);
            badge.setPadding(dp(6),dp(2),dp(6),dp(2));
            badge.setBackground(fill(remote?GREEN:0xf5ffffff,5));
            FrameLayout.LayoutParams badgeLayout=new FrameLayout.LayoutParams(AUTO,AUTO,Gravity.BOTTOM|Gravity.START);
            badgeLayout.setMargins(dp(4),0,0,dp(5));
            badge.setElevation(dp(3));
            tile.addView(badge,badgeLayout);
        }
        if(rows) {
            layout.addView(tile,dp(57),dp(82));
            gap(layout,16);
        } else {
            layout.addView(tile,FULL,AUTO);
            gap(layout,6);
        }
        LinearLayout lines=column();
        lines.addView(line(b.title,rows?17:15,INK,true),FULL,AUTO);
        String info=idx<0?"本地 "+b.format.toUpperCase(Locale.ROOT):Stories.TYPES[idx];
        if(b.id.equals(prefs.getString("last","")) || b.percent>0) info="已读 "+b.percent+"%";
        if(b.cloud || b.temporary) info="云端";

        if(rows) {
            gap(lines,3);
            lines.addView(line(info,12,SUB,false),FULL,AUTO);
            add(layout,lines,0,AUTO,1);
            layout.addView(new Glyph(this,"next",SUB,18),dp(22),dp(30));
        } else layout.addView(lines,FULL,AUTO);
        action(layout,b.title+"，"+info,()->open(b));
        layout.setOnLongClickListener(v->{remove(b);return true;});
        return layout;
    }

    private void remove(Book b) {
        DavAccount a=DavAccount.get(this);
        boolean shared=!a.id.isEmpty() && (b.cloud || b.kindle);
        new AlertDialog.Builder(this).setTitle("移出《"+b.title+"》？")
            .setMessage(shared?"同步书架后，其他设备也会移出这本书。原文件、进度、书签和笔记会保留。":"移除本机的阅读副本和进度。手机上的原文件会保留。")
            .setPositiveButton("移出书架",(d,w)->{
                first=offset=0;
                SharedPreferences.Editor edit=prefs.edit();
                if(!shared) edit.remove("offset:"+b.id);
                if(b.id.equals(prefs.getString("last",""))) edit.remove("last");
                edit.apply();
                if(shared) CloudShelf.membership(this,b,true);
                else books.remove(b);
                refresh();
                Sync.request(this);
            }).setNegativeButton("取消",null).show();
    }

    private void search() {
        EditText field=new EditText(this);
        field.setHint("输入书名");
        field.setSingleLine();
        List<Book> results=new ArrayList<>(items);
        ArrayList<String> titles=new ArrayList<>();
        for(Book b:results) titles.add(b.title);
        ArrayAdapter<String> matches=new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,titles);
        AlertDialog d=new AlertDialog.Builder(this).setCustomTitle(field)
                .setAdapter(matches,(dialog,i)->open(results.get(i))).setNegativeButton("取消",null).create();
        field.setPadding(pad,pad,pad,pad/2);
        field.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable s) {
                matches.clear();
                results.clear();
                for(Book b:items) if(b.title.toLowerCase(Locale.ROOT).contains(s.toString().toLowerCase(Locale.ROOT))) {
                    results.add(b);
                    matches.add(b.title);
                }
            }
        });
        d.show();
        field.requestFocus();
    }

    private void pick() {
        if(loading) return;
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { startActivityForResult(intent,PICK); }
        catch(android.content.ActivityNotFoundException e) { message("请先安装系统文件选择器"); }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=PICK || result!=RESULT_OK || data==null) return;
        Uri uri=data.getData();
        if(uri==null || !"content".equals(uri.getScheme())) {message("无法读取所选文件");return;}
        message("正在导入书籍");
        load(()->books.add(uri),false);
    }

    private interface Import { Book run() throws IOException; }
    private void load(Import job,boolean read) {
        if(loading) return;
        loading=true;
        IO.execute(()->{
            try {
                Book added=job.run();
                if(added!=null && added.kindle) {
                    CloudShelf.membership(this,added,false);
                    Sync.request(this);
                }
                runOnUiThread(()->{
                    loading=false;
                    if(!active || isDestroyed() || isFinishing()) return;
                    if(added!=null && !read) {
                        message("已在书架中 · "+added.title);
                        tab=first=offset=0;
                    }
                    refresh();
                    if(read && added!=null) open(added);
                });
            } catch(IOException|RuntimeException e) {
                runOnUiThread(()->{
                    loading=false;
                    if(!isDestroyed()) { refresh();message(e instanceof Publication.Problem ? e.getMessage() : "导入失败，请检查书籍文件和可用空间"); }
                });
            }
        });
    }

    private void open(Book b) {
        if(loading) return;
        loading=true;
        if(b.cloud) message("正在读取云端书籍…");
        Sync.open(this,b,(ready,status,ok)->{
            loading=false;
            if(!active || isDestroyed() || isFinishing()) return;
            if(!ok) { message(status); refresh(); return; }
            startActivity(new Intent(this,BookActivity.class).putExtra("book",ready.id));
        });
    }
    private void openStory(int i) {
        Book b=byId(Stories.id(i));
        if(b!=null) open(b);
        else load(()->Stories.add(this,books,i),true);
    }
    private void assistant(String action) {
        Intent i=new Intent(this,org.legado.companion.MainActivity.class);
        if(action!=null) i.setAction("org.legado.plus."+action);
        startActivityForResult(i,ASSIST);
    }

    private void heading(String title) {
        gap(body,20);
        body.addView(label(title,18,INK,true));
        gap(body,7);
    }

    private void option(String icon,String title,String desc,Runnable fn) {
        LinearLayout line=row();
        line.setPadding(0,dp(14),0,dp(14));
        View tag=new Glyph(this,icon,GREEN,21);
        tag.setBackground(fill(SOFT,13));
        line.addView(tag,dp(40),dp(40));
        gap(line,13);
        LinearLayout text=column();
        text.addView(label(title,16,INK,true));
        if(!desc.isEmpty()) {
            gap(text,4);
            text.addView(label(desc,13,SUB,false));
        }
        add(line,text,0,AUTO,1);
        gap(line,6);
        line.addView(new Glyph(this,"next",SUB,17),dp(20),dp(22));
        action(line,title,fn);
        body.addView(line);
        rule(body);
    }

    private void discover() {
        option("scan","书源助手","辅助授权、手机填表与伴读",()->assistant(null));
        heading("短篇书房");
        body.addView(label("内置原创短篇，打开即可加入书架。",14,SUB,false));
        gap(body,10);
        for(int i=0;i<Stories.TITLES.length;i++) {
            int idx=i;
            LinearLayout card=row();
            card.setPadding(0,dp(10),0,dp(10));
            Art art=new Art(this,i,Stories.TITLES[i]);
            art.setBackground(fill(WHITE,3));
            art.setClipToOutline(true);
            card.addView(art,dp(47),dp(68));
            gap(card,14);
            LinearLayout detail=column();
            detail.addView(label(Stories.TITLES[i],17,INK,true));
            gap(detail,4);
            detail.addView(label(Stories.TYPES[i],13,SUB,false));
            add(card,detail,0,AUTO,1);
            card.addView(label(byId(Stories.id(i))==null?"加入并读":"阅读",14,GREEN,true));
            gap(card,4);
            card.addView(new Glyph(this,"next",GREEN,16),dp(18),dp(22));
            action(card,null,()->openStory(idx));
            body.addView(card);
        }
    }

    private void kindle() {
        LinearLayout card=column();
        int p=dp(20);
        card.setPadding(p,p,p,p);
        card.setBackground(fill(SOFT,19));
        card.addView(label("连接 Kindle",22,INK,true));
        gap(card,10);
        card.addView(label("在 Kindle 的书源登录页选择手机填表、辅助授权或手机伴读，再扫描配对码。",15,GREEN,false));
        gap(card,18);
        card.addView(button("扫描配对码",true,()->assistant("SCAN")));
        body.addView(card);
        option("grid","手动配对","输入地址与 8 位访问码，仅用于辅助授权",()->assistant("MANUAL"));
        heading("LegadoBox 工具箱");
        body.addView(label("在同一 Wi-Fi 下打开 Kindle 工具箱，可查找它的管理地址。",14,SUB,false));
        gap(body,15);
        TextView scan=button("查找附近的工具箱",false,()->{});
        LinearLayout results=column();
        scan.setOnClickListener(v->{
            results.removeAllViews();
            scan.setText("正在查找…");
            scan.setEnabled(false);
            devices.start(new BoxDiscovery.Listener(){
                public void found(String name,String url) {
                    gap(results,14);
                    results.addView(label(name,16,INK,true));
                    TextView address=label(url,15,GREEN,false);
                    address.setTextIsSelectable(true);
                    results.addView(address);
                }
                public void done(String msg) {
                    scan.setEnabled(true);
                    scan.setText("重新查找");
                    gap(results,15);
                    results.addView(label(msg,14,SUB,false));
                }
            });
        });
        body.addView(scan);
        body.addView(results);
    }

    private void profile() {
        int finished=0, started=0;
        for(Book b:items) {
            if(b.percent==100) finished++;
            else if(b.percent>0 || b.id.equals(prefs.getString("last",""))) started++;
        }
        LinearLayout card=row();
        card.setPadding(dp(8),dp(24),dp(8),dp(24));
        card.setBackground(fill(SOFT,18));
        String[] titles={"藏书","在读","读完"};
        int[] stats={items.size(),started,finished};
        for(int i=0;i<3;i++) {
            LinearLayout block=column();
            block.setGravity(Gravity.CENTER);
            block.addView(line(String.valueOf(stats[i]),26,INK,true),AUTO,AUTO);
            gap(block,4);
            block.addView(line(titles[i],14,GREEN,false),AUTO,AUTO);
            add(card,block,0,AUTO,1);
        }
        body.addView(card);
        heading("云端同步");
        DavAccount account=DavAccount.get(this);
        option("Kindle","WebDAV",account.id.isEmpty()?"未连接":account.auto?"自动同步":"手动同步",
            ()->startActivity(new Intent(this,CloudActivity.class)));
        heading("阅读偏好");
        option("tune","正文字号",prefs.getInt("size",19)+" sp",()->{
            String[] sizes={"16","17","18","19","20","21","22","23","24","25","26","27","28"};
            new AlertDialog.Builder(this).setTitle("正文字号").setSingleChoiceItems(sizes,
                prefs.getInt("size",19)-16,(d,i)->{
                    prefs.edit().putInt("size",i+16).apply();
                    d.dismiss();
                    refresh();
                }).show();
        });
        option("file","导入本地书","TXT、EPUB、MOBI、AZW3",this::pick);
        option("info","关于开源阅读plus","版本 0.1 · 开发中",()->new AlertDialog.Builder(this)
            .setTitle("开源阅读plus")
            .setMessage("开发者  Isword先生\nLegado plus · AGPL-3.0-only\n\n上游项目  LegadoBox\n原作者  @jun3chou\nhttps://github.com/jun3chou/LegadoBox\n\nTXT 导入与局域网发现参考了原作者及贡献者的实现。扫码使用 ZXing Core。\n\n可通过 WebDAV 与 Kindle 共享书架和阅读记录。网页登录由独立的书源助手处理。")
            .setPositiveButton("关闭",null).show());
    }
}
