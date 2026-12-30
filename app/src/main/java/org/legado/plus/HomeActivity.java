package org.legado.plus;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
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
import org.legado.plus.ShelfManager.Tile;
import org.legado.plus.ShelfGroups.Group;

public final class HomeActivity extends Page implements ProgressPanel.Reader {
    private static final String[] TABS={"书架","发现","Kindle","我的"};
    private static final int PICK=2, ASSIST=3, CATALOG=4;
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private Books books;
    private List<Book> items;
    private SharedPreferences prefs;
    private BoxHub devices;
    private LinearLayout root,body;
    private ListView shelf;
    private ShelfManager manager;
    private ShelfView view;
    private CoverEditor coverEditor;
    private ReadingDashboard dashboard;
    private final ReaderThemes themes=new ReaderThemes(this,style->refresh());
    private SourceManager sources;
    private OnlineSearch searchPage;
    private DownloadPanel downloads;
    private SerialUpdates updating;
    private boolean returnToSearch;
    private int tab, pad, first, offset;
    private boolean loading;
    private ReaderOpening opening;
    private boolean active;
    private final SharedPreferences.OnSharedPreferenceChangeListener updates=(prefs,key)->{
        if(active && !loading) scheduleRefresh();
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        root=root();
        prefs=getSharedPreferences("home",MODE_PRIVATE);
        books=new Books(this);
        Entry.prepareShelf(this,books,prefs,IO);
        manager=new ShelfManager(this,IO,state);
        view=new ShelfView(this,state);
        Sync.start(books);
        devices=new BoxHub(this);
        if(state!=null) {
            tab=state.getInt("tab");
            first=state.getInt("first");
            offset=state.getInt("offset");
            if(tab==0 && state.containsKey("coverBook"))
                coverEditor=CoverEditor.restore(this,books,state);
            returnToSearch=state.getBoolean("returnToSearch");
            if(tab==1 && state.getBoolean("onlineSearch")) {
                searchPage=new OnlineSearch(this,true);
                searchPage.restoreLogin(state);
            }
            if(tab==1 && state.containsKey("sources"))
                sources=new SourceManager(this,state.getBundle("sources"));
            if(tab==3 && state.containsKey("dashboard"))
                dashboard=new ReadingDashboard(this,state.getBundle("dashboard"));
            if(tab==3 && dashboard==null && getLastNonConfigurationInstance() instanceof ReaderThemePanel.State s)
                themes.restore(s);
        }
        pad=dp(getResources().getConfiguration().screenWidthDp<360 ? 16:21);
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
        closeOpening();
        active=true;
        books.observe(updates,true);
        DavAccount.prefs(this).registerOnSharedPreferenceChangeListener(synced);
        try {
            getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(network);
            listening=true;
        } catch(RuntimeException unavailable) { listening=false; }
        if(!loading) {
            refresh();
            devices.resumeReading(items);
        }
        Sync.request(this);
        if(tab==3 && dashboard==null) themes.resume();
    }
    private void remember() {
        if(shelf!=null && shelf.getChildCount()>0) {
            first=shelf.getFirstVisiblePosition();
            offset=shelf.getChildAt(0).getTop();
        }
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        remember();
        manager.save(out);
        view.save(out);
        if(coverEditor!=null) coverEditor.save(out);
        out.putInt("tab",tab);
        out.putInt("first",first);
        out.putInt("offset",offset);
        if(sources!=null) out.putBundle("sources",sources.save());
        out.putBoolean("returnToSearch",returnToSearch);
        out.putBoolean("onlineSearch",searchPage!=null);
        if(searchPage!=null) searchPage.saveLogin(out);
        if(dashboard!=null) out.putBundle("dashboard",dashboard.save());
        super.onSaveInstanceState(out);
    }
    @Override protected void onPause() {
        themes.pause();
        if(loading) closeOpening();
        active=false;
        if(downloads!=null) { downloads.dismiss(); downloads=null; }
        if(coverEditor!=null) coverEditor.pause();
        if(searchPage!=null) searchPage.pause();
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
    @Override protected void onStop() {
        closeOpening();
        super.onStop();
    }
    private void closeOpening() {
        if(opening==null) return;
        opening.close();
        opening=null;
        loading=false;
    }
    @Override protected void onDestroy() {
        devices.close();
        if(updating!=null) updating.close();
        if(searchPage!=null && !isChangingConfigurations()) searchPage.close();
        super.onDestroy();
    }
    @Override public Object onRetainNonConfigurationInstance() {
        if(tab==3 && dashboard==null) return themes.state();
        if(coverEditor!=null) return coverEditor.retain();
        if(searchPage!=null) return searchPage.retain();
        return sources==null ? null : sources.retain();
    }
    @Override public void onBackPressed() {
        if(opening!=null) { closeOpening(); return; }
        if(coverEditor!=null) {
            if(coverEditor.close()) { coverEditor=null; refresh(); }
            return;
        }
        if(sources!=null) {
            if(!sources.back()) {
                if(returnToSearch) searchPage=new OnlineSearch(this,sources.searchDraft());
                sources=null;
                returnToSearch=false;
                refresh();
            }
            return;
        }
        if(searchPage!=null) {
            if(!searchPage.back()) { searchPage=null; refresh(); }
            return;
        }
        if(dashboard!=null) {
            dashboard=null;
            refresh();
        } else if(tab!=0) select(0);
        else if(!manager.back() && !clearView()) super.onBackPressed();
    }

    private boolean clearView() {
        if(!view.active()) return false;
        view.clear();
        shelfChanged(true);
        return true;
    }
    private void select(int index) {
        if(tab==index && shelf!=null) {
            if(!manager.back() && !clearView()) shelf.setSelection(0);
            return;
        }
        remember();
        devices.stop();
        tab=index;
        refresh();
    }

    void shelfChanged(boolean top) {
        if(top) first=offset=0;
        else remember();
        if(active && tab==0) refresh();
    }

    private void refresh() {
        shelf=null;
        if(coverEditor!=null) {
            if(coverEditor.show(root)) return;
            coverEditor=null;
        }
        if(searchPage!=null) {
            searchPage.show(root);
            return;
        }
        if(sources!=null) {
            sources.show(root,IO);
            return;
        }
        if(dashboard!=null) {
            dashboard.show(root,IO);
            return;
        }
        items=CloudShelf.visible(this,books.list());
        root.removeAllViews();
        LinearLayout top=row();
        top.setPadding(pad,0,pad-dp(9),0);
        if(tab==0) { manager.reload();view.reload(); }
        Group group=tab==0?manager.current():null;
        if(tab==0 && manager.selecting()) {
            manager.selectionTitle(top);
        } else {
            if(group!=null) {
                top.setPadding(pad-dp(9),0,pad-dp(9),0);
                tool(top,"back","返回书架",manager::back);
            } else if(tab==0) {
                ImageView mark=new ImageView(this);
                mark.setImageResource(org.legado.companion.R.drawable.book);
                top.addView(mark,dp(29),dp(29));
                gap(top,9);
            }
            TextView title=line(group!=null?group.name:tab==0?"开源阅读plus":TABS[tab],tab==0?21:25,INK,true);
            title.setLetterSpacing(.025f);
            if(group==null && tab==0) {
                title.setHorizontallyScrolling(false);
                title.setAutoSizeTextTypeUniformWithConfiguration(14,21,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            }
            add(top,title,0,AUTO,1);
            if(tab==0) {
                if(group==null) {
                    List<Book> serials=new ArrayList<>();
                    for(Book book:items) if(book.online!=null) serials.add(book);
                    if(!serials.isEmpty()) tool(top,"refresh","刷新书架目录",
                            ()->updating=SerialUpdates.shelf(this,IO,serials));
                }
                tool(top,"search","搜索书架",this::search);
                if(group==null) tool(top,"plus","导入书籍",this::chooseImport);
                else tool(top,"tune","分组设置",()->manager.options(group));
            } else if(tab==1) {
                TextView link=line("通过链接添加",14,GREEN,true);
                link.setBackground(fill(SOFT,14));
                link.setPadding(dp(12),dp(10),dp(12),dp(10));
                link.setMaxWidth(dp(getResources().getConfiguration().screenWidthDp/2));
                action(link,"通过链接添加",()->BookLinkPanel.open(this,false));
                top.addView(link,AUTO,AUTO);
                gap(top,9);
            }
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
        if(tab==0 && manager.selecting()) {
            manager.selectionActions(root,pad);
            return;
        }
        LinearLayout bar=row();
        bar.setPadding(dp(4),dp(5),dp(4),dp(6));
        for(int i=0;i<TABS.length;i++) {
            int idx=i, color=tab==i ? GREEN : SUB;
            LinearLayout btn=column();
            btn.setGravity(Gravity.CENTER);
            FrameLayout spot=new FrameLayout(this);
            if(i==tab) spot.setBackground(fill(SELECTED,18));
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
                if(shared) return Long.compare(b.displayOpened,a.displayOpened);
                return a.opened==b.opened?a.id.compareTo(b.id):Long.compare(b.opened,a.opened);
            });
        }
        List<Book> matches=manager.matching(items,view,true);
        List<Tile> tiles=manager.project(matches,alpha,view.active());
        if(items.isEmpty() && tiles.isEmpty() && manager.current()==null && !view.active() && !manager.selecting()) {
            emptyShelf();
            return;
        }
        shelf=new ListView(this);
        shelf.setDivider(null);
        shelf.setSelector(android.R.color.transparent);
        shelf.setVerticalScrollBarEnabled(false);
        LinearLayout head=column();
        head.setPadding(pad,dp(3),pad,0);
        Group group=manager.current();
        if(!manager.error().isEmpty()) head.addView(label(manager.error(),14,INK,false));
        if(!manager.selecting()) {
            if(group==null && !view.active()) {
                Book last=byId(prefs.getString("last",""));
                if(last!=null) {
                    head.addView(featured(last));
                    gap(head,5);
                }
            }
            LinearLayout strip=row();
            String caption=view.active()?"筛选结果":group==null?"我的书架":"组内书籍";
            int count=matches.size();
            float scale=getResources().getConfiguration().fontScale;
            boolean compact=getResources().getConfiguration().screenWidthDp<350*scale;
            if(!compact) {
                strip.addView(line(caption,17,INK,true));
                gap(strip,6);
            }
            add(strip,line(count+(compact?" 本":""),compact?16:14,compact?INK:SUB,compact),0,AUTO,1);
            LinearLayout order=row();
            order.addView(new Glyph(this,"sort",SUB,17),dp(23),dp(46));
            order.addView(line(alpha?"书名":"最近",13,SUB,false));
            action(order,"书架排序",()->{
                new AlertDialog.Builder(this).setTitle("书架排序")
                    .setSingleChoiceItems(new String[]{"最近阅读","书名"},alpha?1:0,(d,w)->{
                        prefs.edit().putBoolean("titleSort",w==1).apply();
                        shelfChanged(true);
                        d.dismiss();
                    }).show();
            });
            strip.addView(order);
            gap(strip,4);
            View filters=tool(strip,"filter","筛选书架",view::filters);
            if(view.active()) filters.setBackground(fill(SOFT,14));
            tool(strip,rows?"grid":"rows",rows?"封面视图":"列表视图",()->{
                prefs.edit().putBoolean("rows",!rows).apply();
                shelfChanged(true);
            });
            strip.addView(manager.manage());
            strip.setPadding(0,0,0,dp(3));
            head.addView(strip);
            if(view.active()) view.summary(head);
        } else {
            head.addView(line(view.active()?"筛选结果 · "+matches.size()+" 本":group==null?"全部书籍":group.name,15,SUB,true),FULL,dp(40));
        }
        if(tiles.isEmpty()) {
            gap(head,24);
            head.addView(label(view.active()?"没有符合条件的书":group==null?"书架上还没有书":"这个分组还没有书",18,INK,true));
            gap(head,9);
            if(view.active()) {
                head.addView(label("试试其他书名、作者或筛选条件。",15,SUB,false));
            } else if(group!=null) {
                head.addView(label("在主书架点「管理」，选中书籍后移入这个分组。",15,SUB,false));
                gap(head,18);
                head.addView(button("返回主书架",true,()->{manager.reset();shelfChanged(true);}));
            } else if(!manager.selecting()) {
                head.addView(label("从手机选书，用 Wi-Fi 传书，或通过链接添加在线书。",15,SUB,false));
                gap(head,18);
                head.addView(button("导入书籍",true,this::chooseImport));
            }
        }
        shelf.addHeaderView(head,null,false);
        int width=getResources().getConfiguration().screenWidthDp;
        int cols=rows?1:Math.max(2,Math.min(7,(width-12)/109));
        shelf.setAdapter(new BaseAdapter() {
            public int getCount() { return (tiles.size()+cols-1)/cols; }
            public Object getItem(int i) { return tiles.get(i*cols); }
            public long getItemId(int i) { return i; }
            public boolean isEnabled(int i) { return false; }
            public boolean areAllItemsEnabled() { return false; }
            public View getView(int position,View recycled,ViewGroup parent) {
                if(recycled!=null && Integer.valueOf(position).equals(recycled.getTag())) return recycled;
                LinearLayout line=row();
                if(!rows) line.setGravity(Gravity.TOP);
                line.setTag(position);
                line.setPadding(pad,0,pad,dp(12));
                for(int col=0;col<cols;col++) {
                    int i=position*cols+col;
                    if(col>0) gap(line,17);
                    View entry=i>=tiles.size()?new Space(HomeActivity.this):shelfCell(tiles.get(i),rows);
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
        // A remote choice can arrive while the previous edition is open.
        // Keep the featured slot in that family when returning to the shelf.
        if(id.startsWith("cloud://")) {
            String root=CloudShelf.journal(this,DavAccount.get(this).id).getString("edition:"+id,null);
            if(root!=null) for(Book b:items) if(root.equals(b.groupIdentity)) return b;
        }
        return null;
    }

    private void emptyShelf() {
        first=offset=0;
        ScrollView scroll=new ScrollView(this);
        body=column();
        body.setPadding(pad,dp(3),pad,dp(25));
        body.addView(featured(null));
        heading("更多添加方式");
        option("refresh","WebDAV 同步","从云端同步书架和阅读进度",
                ()->startActivity(new Intent(this,CloudActivity.class)));
        option("Kindle","连接 Kindle","从设备书架取回原书",()->select(2));
        option("search","在线搜书","从已启用的书源中查找",()->{
            tab=1;
            searchPage=new OnlineSearch(this,false);
            refresh();
        });
        scroll.addView(body,FULL,AUTO);
        add(root,scroll,FULL,0,1);
    }

    private View featured(Book b) {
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
        String last=fresh?"我的书架":"上次阅读";
        if(!fresh && SerialUpdates.count(b)>0) last+=" · "+SerialUpdates.count(b)+" 章更新";
        TextView caption=line(last,12,GREEN,true);
        caption.setLetterSpacing(.13f);
        copy.addView(caption);
        gap(copy,4);
        TextView name=line(fresh?"添加第一本书":b.title,25,INK,true);
        name.setTypeface(Typeface.create("serif",Typeface.BOLD));
        if(fresh) name.setAutoSizeTextTypeUniformWithConfiguration(14,25,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        copy.addView(name,FULL,AUTO);
        gap(copy,4);
        String progress=fresh ? "本地文件、Wi-Fi 传书或链接" : (b.rich ? b.format.toUpperCase(Locale.ROOT) : "第 "+(b.chapter+1)+" 章")+"  ·  已读 "+b.percent+"%";
        if(!fresh && (b.cloud || b.temporary)) progress="云端 · 点击继续阅读";
        boolean conflict=!fresh && b.cloudState==3;
        if(conflict) progress="多台设备的进度不同";
        int detail=appearance.original()?0xff385e51:AppAppearance.mix(INK,GREEN,.35f);
        copy.addView(fresh?label(progress,13,detail,false):line(progress,13,detail,false),FULL,AUTO);
        gap(copy,12);
        LinearLayout read=row();
        read.setPadding(dp(15),dp(8),dp(12),dp(8));
        read.setBackground(fill(GREEN,22));
        read.addView(line(fresh?"导入书籍":conflict?"选择进度":"继续阅读",14,WHITE,true));
        gap(read,7);
        read.addView(new Glyph(this,"go",WHITE,17),dp(18),dp(18));
        copy.addView(read,AUTO,AUTO);
        box.addView(copy,new FrameLayout.LayoutParams(dp((int)(width*.49f)),AUTO,Gravity.CENTER_VERTICAL));
        action(box,null,()->{ if(fresh) chooseImport(); else open(b); });
        return box;
    }

    void editCover(Book book) {
        remember();
        coverEditor=new CoverEditor(this,book);
        refresh();
    }

    FrameLayout cover(Book b,boolean small,boolean rows) {
        FrameLayout tile=new FrameLayout(this);
        Art art=new Art(this,b.title);
        art.setBackground(fill(WHITE,small?2:4));
        art.setElevation(dp(small?1:2));
        art.setClipToOutline(true);
        tile.addView(art,FULL,small || rows?FULL:AUTO);
        CloudCovers.bind(this,b,tile);
        return tile;
    }

    private FrameLayout collage(List<Book> members,boolean rows) {
        int total=members.size(),n=Math.min(4,total);
        int edge=dp(rows?4:7),gap=dp(rows?2:4);
        int caption=rows?0:dp(21);
        FrameLayout tile=new FrameLayout(this) {
            private void place(int index,int x,int y,int w,int h) {
                FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)getChildAt(index).getLayoutParams();
                p.leftMargin=x;
                p.topMargin=y;
                p.width=Math.max(1,w);
                p.height=Math.max(1,h);
            }
            @Override protected void onMeasure(int width,int height) {
                int w=MeasureSpec.getSize(width);
                int h=MeasureSpec.getMode(height)==MeasureSpec.EXACTLY?
                    MeasureSpec.getSize(height):Math.round(w*1.36f);
                int areaW=w-2*edge,areaH=h-caption-edge-(rows?edge:0);
                if(n==1 || n==2) {
                    // Stagger the pair vertically so both titles remain visible.
                    int cw=Math.round(Math.min(areaW*(n==1 ? .88f : .64f),areaH/(n==1 ? 1.36f : 1.9f)));
                    int ch=Math.round(cw*1.36f);
                    if(n==1) place(0,(w-cw)/2,edge+(areaH-ch)/2,cw,ch);
                    else {
                        place(0,w-edge-cw,edge,cw,ch);
                        place(1,edge,edge+areaH-ch,cw,ch);
                    }
                } else if(n>=3) {
                    int cw=Math.round(Math.min((areaW-gap)/2f,n==4?(areaH-gap)/2.72f:areaH/2.25f));
                    int ch=Math.round(cw*1.36f);
                    int left=(w-2*cw-gap)/2;
                    int top=edge+(n==4?(areaH-2*ch-gap)/2:0);
                    place(0,left,top,cw,ch);
                    place(1,left+cw+gap,top,cw,ch);
                    if(n==3) {
                        int front=Math.round(cw*1.16f),fh=Math.round(front*1.36f);
                        place(2,(w-front)/2,edge+areaH-fh,front,fh);
                    } else {
                        place(2,left,top+ch+gap,cw,ch);
                        place(3,left+cw+gap,top+ch+gap,cw,ch);
                    }
                }
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY));
            }
        };
        tile.setBackground(fill(SELECTED,7));
        if(n==0) {
            FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(FULL,FULL);
            p.bottomMargin=caption;
            tile.addView(new Glyph(this,"书架",GREEN,rows?21:31),p);
        }
        for(int k=0;k<n;k++) {
            // The most recent book is on top in the overlapping layouts.
            int at=n==4?k:(k+1)%n;
            FrameLayout miniature=cover(members.get(at),true,rows);
            miniature.setBackground(fill(WHITE,2));
            miniature.setElevation(dp(k==n-1 && n<4?2:1));
            tile.addView(miniature,new FrameLayout.LayoutParams(AUTO,AUTO,Gravity.TOP|Gravity.LEFT));
        }
        if(!rows) {
            TextView count=line(total==0?"空分组":"分组 · "+total+" 本",11,GREEN,true);
            count.setGravity(Gravity.CENTER);
            tile.addView(count,new FrameLayout.LayoutParams(FULL,caption,Gravity.BOTTOM));
        }
        return tile;
    }

    private void badge(FrameLayout tile,String text,boolean dark) {
        TextView label=label(text,11,dark?WHITE:INK,true);
        label.setPadding(dp(6),dp(2),dp(6),dp(2));
        label.setBackground(fill(dark?GREEN:WHITE,5));
        FrameLayout.LayoutParams layout=new FrameLayout.LayoutParams(AUTO,AUTO,Gravity.BOTTOM|Gravity.START);
        layout.setMargins(dp(4),dp(4),0,dp(5));
        label.setElevation(dp(3));
        tile.addView(label,layout);
    }

    private View shelfCell(Tile item,boolean rows) {
        Book b=item.book;
        LinearLayout layout=rows?row():column();
        FrameLayout tile;
        String info;
        int unread=0;
        if(item.group!=null) {
            for(Book member:item.members) unread+=SerialUpdates.count(member);
            tile=collage(item.members,rows);
            info="分组，"+item.members.size()+" 本";
        } else {
            unread=SerialUpdates.count(b);
            tile=cover(b,false,rows);
            boolean remote=b.temporary || b.cloud;
            if(b.cloudState==3) badge(tile,"待选",true);
            else if(remote || b.kindle) badge(tile,remote?"云端":b.online!=null?"在线":"本地",remote);
            info=b.online!=null?"在线":"本地 "+b.format.toUpperCase(Locale.ROOT);
            if(b.id.equals(prefs.getString("last","")) || b.percent>0) info="已读 "+b.percent+"%";
            if(remote) info="云端";
            if(b.cloudState==3) info+=" · 进度待确认";
        }
        if(unread>0) info=unread+" 章更新 · "+info;
        if(rows) {
            layout.addView(tile,dp(57),dp(82));
            gap(layout,16);
        } else {
            layout.addView(tile,FULL,AUTO);
            gap(layout,6);
        }
        LinearLayout lines=column();
        TextView name=line(item.name(),rows?17:15,INK,true);
        if(item.pinned) {
            name.setCompoundDrawablesRelative(Glyph.pin(GREEN,dp(rows?17:15)),null,null,null);
            name.setCompoundDrawablePadding(dp(3));
        }
        lines.addView(name,FULL,AUTO);
        if(rows) {
            gap(lines,3);
            String subtitle=b==null?info:(unread>0?unread+" 章更新 · ":"")+ShelfView.description(b);
            lines.addView(line(subtitle,13,SUB,false),FULL,AUTO);
            add(layout,lines,0,AUTO,1);
            if(!manager.selecting()) layout.addView(new Glyph(this,"next",SUB,18),dp(22),dp(30));
        } else {
            if(unread>0) lines.addView(line(unread+" 章更新",12,GREEN,true),FULL,AUTO);
            layout.addView(lines,FULL,AUTO);
        }
        String desc=item.name()+"，"+info+(item.pinned?"，已置顶":"");
        if(item.group!=null) {
            action(layout,desc,()->manager.enter(item.group));
            layout.setOnLongClickListener(v->{manager.options(item.group);return true;});
        } else if(manager.selecting()) manager.selectable(layout,tile,b,desc);
        else {
            action(layout,desc,()->open(b));
            layout.setOnLongClickListener(v->{manager.options(b,()->remove(b));return true;});
        }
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
        view.search(manager.matching(items,view,false));
    }
    void openFromSearch(Book result) {
        Book current=byId(result.id);
        if(current!=null && current.id.equals(result.id)) open(current);
        else message("书架已更新，请重新查找");
    }
    void includeInRefresh(Book book,boolean enabled) {
        SerialUpdates.include(this,book,enabled);
    }

    private void chooseImport() {
        if(active && !loading) BookLinkPanel.open(this,true);
    }
    void linkAdded() {
        manager.reset();
        view.clear();
        tab=first=offset=0;
        refresh();
        message("已加入书架");
    }

    void wifiTransfer() {
        if(active && !loading) startActivity(new Intent(this,WifiTransferActivity.class));
    }

    void pick() {
        if(loading) return;
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { startActivityForResult(intent,PICK); }
        catch(android.content.ActivityNotFoundException e) { message("请先安装系统文件选择器"); }
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==CATALOG) {
            if(result==RESULT_OK) linkAdded();
            return;
        }
        if(themes.result(request,result,data)) return;
        if(devices.result(request,result,data)) return;
        if(coverEditor!=null && coverEditor.result(request,result,data)) return;
        if(sources!=null && sources.result(request,result,data)) return;
        if(request!=PICK || result!=RESULT_OK || data==null) return;
        Uri uri=data.getData();
        if(uri==null || !"content".equals(uri.getScheme())) {message("无法读取所选文件");return;}
        message("正在导入书籍");
        load(()->books.add(uri));
    }

    interface Import { Book run() throws IOException; }
    void load(Import job) {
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
                    if(added!=null) {
                        message("已在书架中 · "+added.title);
                        manager.reset();
                        view.clear();
                        tab=first=offset=0;
                    }
                    refresh();
                });
            } catch(IOException|RuntimeException e) {
                runOnUiThread(()->{
                    loading=false;
                    if(!isDestroyed()) { refresh();message(e instanceof Publication.Problem ? e.getMessage() : "导入失败，请检查书籍文件和可用空间"); }
                });
            }
        });
    }

    void open(Book b) { openOnline(b,-1); }
    @Override public void readSelected(String owner,String id,boolean useLocal) {
        if(!active || loading || !owner.equals(DavAccount.get(this).id)) return;
        // While search owns the screen the normal shelf adapter is detached.
        // Resolve a progress choice against the latest projection in that case.
        if(searchPage!=null) items=CloudShelf.visible(this,books.list());
        Book b=byId(id);
        if(b==null || !b.id.equals(id) || CloudShelf.journal(this,owner).getBoolean("hidden:"+CloudShelf.id(id),false))
            return;
        if(useLocal) {
            if(books.local(id)!=null) startActivity(new Intent(this,BookActivity.class).putExtra("book",id));
        } else open(b);
    }
    void openOnline(Book b,int chapter) {
        if(loading || opening!=null) return;
        if(chapter<0 && b.cloudState==3) {
            ProgressPanel.show(this,DavAccount.get(this).id,CloudShelf.id(b.id),b.cloud?null:b.id);
            return;
        }
        loading=true;
        ReaderOpening request=ReaderOpening.show(this,root,b,android.os.SystemClock.uptimeMillis());
        opening=request;
        Sync.open(this,b,(ready,status,annotations)->{
            if(opening!=request) return;
            loading=false;
            if(!active || isDestroyed() || isFinishing()) { closeOpening(); return; }
            if(ready==null) { closeOpening(); message(status); refresh(); return; }
            if(chapter>=0 && (b.online==null || ready.online==null ||
                    !b.online.catalog.equals(ready.online.catalog))) {
                closeOpening();
                message("目录已更新，请重新选择章节");
                refresh();
                return;
            }
            if(ready.online!=null && chapter<0 && !status.isEmpty()) message(status);
            request.launch(this,ready.id,chapter);
        });
        // Sync.open completes inline for local books without a cloud account.
        if(loading && opening==request) request.preload(IO,books,b,chapter,
                chapter>=0 && chapter!=b.chapter?0:prefs.getInt("offset:"+b.id,0));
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
        option(new Glyph(this,icon,GREEN,21),title,desc,fn);
    }

    private void option(View tag,String title,String desc,Runnable fn) {
        LinearLayout line=row();
        line.setPadding(0,dp(14),0,dp(14));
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

    void manageSearchSources() {
        if(searchPage==null) return;
        OnlineSearch.Draft draft=searchPage.draft();
        searchPage.close();
        searchPage=null;
        returnToSearch=true;
        sources=new SourceManager(this,null);
        sources.fromSearch(draft);
        refresh();
    }

    void searchSource(OnlineSearch.Draft draft) {
        if(sources==null || !active || !draft.account().equals(DavAccount.get(this).id)) return;
        SearchScope.remember(this,draft.account(),draft.key());
        sources=null;
        returnToSearch=false;
        searchPage=new OnlineSearch(this,draft);
        refresh();
    }

    void offline(Book book) {
        if(active && !loading && book.online!=null && !isFinishing() && !isDestroyed())
            OfflinePanel.open(this,book,book.chapter,(index,fragment)->openOnline(book,index));
    }

    void switchSource(Book book) {
        if(active && !loading) SwitchPanel.open(this,book);
    }

    void exportBook(Book book) {
        if(active && !loading) ExportPanel.open(this,book);
    }

    void refreshCatalog(List<Book> books) {
        updating=new SerialUpdates(this,IO,books,null,null);
    }
    void resumeRefresh(SerialUpdates.Resume action) {
        updating=action.start(this,IO,null);
    }

    void downloads(Book book) {
        if(active && !isFinishing() && !isDestroyed())
            downloads=DownloadPanel.open(this,book,book==null?0:book.chapter);
    }

    private void discover() {
        option("search","在线搜书","按书名或作者搜索，查看目录并阅读",()->{
            searchPage=new OnlineSearch(this,false);
            refresh();
        });
        ImageView icon=new ImageView(this);
        icon.setImageResource(R.drawable.ic_cloud_download);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setColorFilter(GREEN);
        option(icon,"下载任务","查看离线章节进度，重试失败的下载",()->downloads(null));
        option("rows","书源管理","导入、登录、编辑和同步书源",()->{
            sources=new SourceManager(this,null);
            refresh();
        });
        option("read","Z-Library","搜索电子书，下载到本机书架",()->catalog(false));
        option("grid","Kmoe 漫画","搜索漫画，选择分卷下载",()->catalog(true));
        option("file","站点下载记录","查看本机已下载的图书和漫画",()->{
            if(!loading) startActivity(new Intent(this,CatalogActivity.class).putExtra("downloads",true));
        });
    }

    private void catalog(boolean comics) {
        if(!loading) startActivityForResult(new Intent(this,CatalogActivity.class)
                .putExtra("comics",comics),CATALOG);
    }

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        devices.permission(request,grants);
    }

    void refreshBox() {
        if(active && tab==2) refresh();
    }

    private void kindle() {
        devices.render(body);
        heading("书源助手");
        option("scan","扫描配对码","登录 Kindle 书源，也可辅助授权或伴读",()->assistant("SCAN"));
        option("grid","手动配对","输入书源登录页的地址和 8 位访问码",()->assistant("MANUAL"));
        heading("跨端同步");
        int pending=0;
        for(Book book:items) if(book.cloudState==3) pending++;
        option("refresh","WebDAV 同步",pending==0?"同步书架、阅读进度、书签和笔记":pending+" 本书的阅读进度待确认",
                ()->startActivity(new Intent(this,CloudActivity.class)));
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
        option("read","阅读统计","阅读时长、热力图与单本排行",()->{
            dashboard=new ReadingDashboard(this,null);
            refresh();
        });
        heading("云端同步");
        DavAccount account=DavAccount.get(this);
        option("Kindle","WebDAV",account.id.isEmpty()?"未连接":account.httpBlocked()?"HTTP 已关闭":account.auto?"自动同步":"手动同步",
            ()->startActivity(new Intent(this,CloudActivity.class)));
        heading("阅读偏好");
        option("tune","外观",appearance.theme().title+" · "+appearance.mode().title,
                ()->AppearancePanel.open(this));
        ReadingStyle style=ReadingStyle.load(this);
        option("typography","阅读主题",LocalFonts.name(this,style.font())+" · "+style.size()+" sp",themes::open);
        option("read","词典与生词本","离线查词、导入词典和复习",()->startActivity(new Intent(this,WordsActivity.class)));
        option("file","导入本地书","从手机选择电子书或文档",this::pick);
        option("wifi","Wi-Fi 传书","接收书籍、字体、词典和书源",this::wifiTransfer);
        heading("应用");
        option("refresh","在线升级","当前版本 "+AppUpdate.current(this),()->startActivity(new Intent(this,UpdateActivity.class)));
        option("info","关于开源阅读plus","开发者、上游项目和许可",()->AppCredits.about(this));
    }
}
