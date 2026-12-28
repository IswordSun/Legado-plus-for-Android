// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.UnderlineSpan;
import android.view.ActionMode;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONArray;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only locally indexed text enters this reader. Web login lives in another process. */
public final class BookActivity extends Page implements RichPage.Actions {
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private Books books;
    private Books.Book book;
    private SharedPreferences prefs;
    private ReaderViewport scroll;
    private ReaderMenu menu;
    private ReaderDevicePanel device;
    private final ReaderPageIndex pageIndex=new ReaderPageIndex();
    private int volumeKeys;
    private CharSequence displayContent;
    private LinearLayout contents;
    private View titleGap;
    private final ReaderThemes themes=new ReaderThemes(this,this::applyStyle);
    private WordPanel.State word;
    private WordPanel lookup;
    private ReadingStyle style;
    private View typography;
    private final ArrayDeque<int[]> history=new ArrayDeque<>();
    private ReaderImages images;
    private RichPage rendering;
    private JSONObject data;
    private JSONArray navigation;
    private ChapterStops stops;
    private ChapterStops.Section section;
    private int[] bodyReturn;
    private int activeStop=-1;
    private static final int LAST_STOP=-1;
    private int[] depths;
    private ImageView download;
    private DownloadPanel downloads;
    private ReaderContents directory;
    private SerialUpdates updating;
    private ReaderRecovery recovery;
    private View bottom,notes,tocButton;
    private int openingIndex,openingOffset,failedIndex=-1;
    private String openingFailure;
    private boolean preview,held;
    private static final String CHANGED="正文已变化，无法定位云端进度";
    private CloudShelf.OnlinePosition pending;
    private TextView title,prose,previous,next,count,restore;
    private ImageView bookmark;
    private List<String> titles;
    private TxtPosition page;
    private final List<Marks.Entry> bookmarks=new ArrayList<>();
    private final List<Integer> anchors=new ArrayList<>();
    private Marks.Entry visibleBookmark;
    private boolean selecting,marksPending;
    private int marksVersion;
    private final SharedPreferences.OnSharedPreferenceChangeListener marksChanged=(prefs,key)->{
        if(book!=null && book.id.equals(key)) {
            marksPending=true;
            marksVersion++;
            // A local edit redraws immediately, before this callback runs.
            prose.post(this::refreshPendingMarks);
        }
    };
    private int chapter,restoredY,restoredOffset;
    private boolean ready,completed,jumped,reading,focused;
    private ReadingClock clock;
    private final Runnable sampleTime=this::trackReading;
    private PageSpread spread;
    private boolean singlePage;
    private int generation;
    private long pageReadyAt;
    private final Runnable resizePage=()->{
        if(ready && spread!=null && (spread.width!=scroll.getWidth() || spread.height!=scroll.getHeight()))
            load(chapter,0,null);
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        books=new Books(this);
        prefs=getSharedPreferences("home",MODE_PRIVATE);
        String id=getIntent().getStringExtra("book");
        for(Books.Book item: books.list()) if(item.id.equals(id)) book=item;
        if(book==null || book.cloud) {finish();return;}
        clock=new ReadingClock(state==null?0:state.getInt("readingMillis"),
                (day,seconds)->ReadingStats.record(getApplicationContext(),book,day,seconds));
        Sync.reading(this,id,true);
        reading=true;
        if(state==null) {
            long now=System.currentTimeMillis();
            prefs.edit().putString("last",id).putLong("last-user-open",now).apply();
            books.resume(book,-1,-1,0,now);
        }
        singlePage=prefs.getBoolean("single:"+id,false);
        LinearLayout root=root();
        device=new ReaderDevicePanel(this);
        android.widget.FrameLayout stage=new android.widget.FrameLayout(this);
        add(root,stage,FULL,0,1);
        scroll=new ReaderViewport(this,new ReaderViewport.Actions() {
            public boolean selecting() { return ready && (BookActivity.this.selecting || prose.hasSelection()); }
            public void turn(boolean forward) { turnPage(forward); }
            public void tap(float x,float y) { tapPage(x,y); }
        });
        stage.addView(scroll,FULL,FULL);
        menu=new ReaderMenu(this,stage,scroll,book.online!=null);
        menu.progress.setOnClickListener(v->{
            if(!ready || !reading || menu.visible() || extra() || selecting || prose.hasSelection() ||
                    spread==null && !scroll.paginated()) return;
            device.whole(!device.whole());
            if(!device.whole()) pageIndex.pause();
            updateFooter();
        });
        bookmark=menu.bookmark;
        action(bookmark,"添加书签",this::toggleBookmark);
        notes=menu.notes;
        action(notes,"书签与笔记",this::showMarks);
        download=menu.download;
        action(download,null,this::keepBook);
        restore=menu.restore;
        if(restore!=null) action(restore,"重新检查插图和脚注",this::restoreVisual);
        else showDownloadState();
        tocButton=menu.toc;
        action(tocButton,"目录",()->showContents(false));
        findButton=menu.find;
        action(findButton,"全书查找",()->showFind(null));
        typography=menu.typography;
        action(typography,"阅读排版",()->{
            if(ready && reading && spread==null && !rendering.full) themes.open();
        });
        action(menu.device,"设备",()->{
            if(!ready) return;
            menu.show(false);
            device.show(spread!=null || rendering.full,()->{
                if(ready && reading) load(chapter,readingOffset(),null,"",false,singlePage,true);
            });
        });
        action(menu.script,null,()->{
            if(!ready || rendering.full) return;
            device.simplified(!device.simplified());
            menu.show(false);
            load(chapter,readingOffset(),null,"",false,singlePage,true);
        });
        bottom=menu.bottom;
        previous=menu.previous;
        count=menu.count;
        next=menu.next;
        previous.setOnClickListener(v->{menu.show(false);step(false);});
        next.setOnClickListener(v->{menu.show(false);step(true);});
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(ready && (r-l!=or-ol || b-t!=ob-ot)) {
                if(spread!=null) {
                    scroll.removeCallbacks(resizePage);
                    scroll.postDelayed(resizePage,120);
                } else if(scroll.paginated()) {
                    int anchor=readingOffset();
                    paginate(anchor,false);
                    updateFooter();
                    updateBookmark();
                }
            }
        });
        scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->{
            if(!scroll.paginated()) {
                updateBookmark();
                updateFooter();
            }
        });
        contents=column();
        style=ReadingStyle.load(this);
        title=label("",24,GREEN,true);
        contents.addView(title);
        titleGap=new android.widget.Space(this);
        contents.addView(titleGap,1,dp(22));
        prose=label("",style.size(),INK,false);
        prose.setTextIsSelectable(true);
        prose.setCustomSelectionActionModeCallback(new Selection());
        images=new ReaderImages(prose);
        style.applyTo(prose);
        contents.addView(prose);
        scroll.addView(contents,FULL,AUTO);
        if(book.online!=null) {
            recovery=new ReaderRecovery(this);
            root.addView(recovery,FULL,AUTO);
        }
        addFindBar(root);
        completed=book.percent==100;
        // Activity recreation can race a catalogue refresh. Never replay indices
        // from another generation over the URL-mapped progress saved in Books.
        boolean sameCatalog=state!=null && (book.online==null ||
                book.online.catalog.equals(state.getString("catalog",book.online.catalog)));
        if(sameCatalog) {
            if(getLastNonConfigurationInstance() instanceof ReaderState saved && saved.id.equals(book.id)
                    && saved.account.equals(DavAccount.get(this).id)) {
                if(saved.find!=null && saved.find.scan.belongs(this,book)) {
                    find=saved.find.scan;
                    draft=saved.find.input;
                    resumeScan=saved.find.resume;
                }
                noteState=saved.state;
                resumeNotes=saved.resumeNotes;
                exportingNotes=saved.exporting;
                themes.restore(saved.theme);
                word=saved.word;
            }
            bodyReturn=state.getIntArray("return");
            int[] trail=state.getIntArray("history");
            if(trail!=null) for(int i=0;i+1<trail.length;i+=2) history.addLast(new int[]{trail[i],trail[i+1]});
            completed=state.getBoolean("completed",completed);
        }
        scroll.post(()->{
            if(!isDestroyed() && !isFinishing()) {
                int index=sameCatalog?state.getInt("chapter",book.chapter):book.chapter;
                int offset=prefs.getInt("offset:"+id,0);
                if(sameCatalog) offset=state.getInt("offset",offset);
                if(book.online!=null) {
                    int selected=state==null?getIntent().getIntExtra("startChapter",-1):-1;
                    boolean resume=!sameCatalog || !state.containsKey("chapter");
                    if(resume && selected>=0 && selected<book.count && selected!=book.chapter) {
                        index=selected;
                        offset=0;
                    }
                    String failure=sameCatalog?state.getString("openingFailure"):null;
                    preview=sameCatalog && state.getBoolean("preview");
                    prepareOnline(index,offset,resume && selected<0,false,failure);
                } else if(index<0 || index>=book.count || index>=book.linearCount && bodyReturn==null) load(0,0,null);
                else load(index,offset,null);
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if(book!=null && book.online!=null) state.putString("catalog",book.online.catalog);
        if(page!=null) {
            state.putInt("chapter",chapter);
            state.putInt("offset",ready && prose.getLayout()!=null?readingOffset():restoredOffset);
            state.putIntArray("return",bodyReturn);
            state.putBoolean("completed",completed);
            int[] trail=new int[history.size()*2];
            int i=0;
            for(int[] ref:history) {trail[i++]=ref[0];trail[i++]=ref[1];}
            state.putIntArray("history",trail);
        }
        if(page==null && openingFailure!=null) state.putString("openingFailure",openingFailure);
        state.putBoolean("preview",preview);
        if(clock!=null) state.putInt("readingMillis",clock.remainder());
        super.onSaveInstanceState(state);
    }

    void refreshCatalog() {
        if(!ready || book.online==null || page==null) return;
        clearFind();
        savePosition();
        String address=page.chapter;
        int request=++generation;
        updating=new SerialUpdates(this,io,java.util.Collections.singletonList(book),address,updated->{
            if(request!=generation) return;
            // All body, mark and image offsets belong to the same URL. Re-index
            // the controls without reloading the page or changing scrollY.
            history.removeIf(ref->{
                ref[0]=updated.online.loadedIndex(book.online.loadedLink(ref[0]));
                return ref[0]<0;
            });
            book=updated;
            titles=book.online.loadedTitles();
            chapter=book.online.loadedIndex(address);
            completed=completed && chapter==book.linearCount-1;
            if(!rendering.heading.isEmpty()) title.setText(titles.get(chapter));
            stops=new ChapterStops(book.linearCount,navigation,book::logical);
            section=stops.resolve(chapter,page,data);
            activeStop=-1;
            updateFooter();
            updateBookmark();
            if(reading) showContents(false);
        });
    }

    private void showContents(boolean savedOnly) {
        if(directory!=null || titles==null || !ready && failedIndex<0) return;
        menu.show(false);
        directory=new ReaderContents(this,book,titles,depths,navigation,page==null?failedIndex:chapter,
                page,page==null?new JSONObject():data,page==null?0:readingOffset(),io,(index,fragment)->{
            if(page==null && (index!=openingIndex || CHANGED.equals(openingFailure))) {
                preview=true;
                pending=null;
            }
            int offset=page==null && index==openingIndex?openingOffset:0;
            load(index,offset,null,fragment,false);
        });
        directory.show(savedOnly,()->directory=null);
    }

    // Load the table independently. A failed body must not take the table
    // down with it, and choosing a saved chapter never needs another DAV call.
    private void prepareOnline(int index,int offset,boolean resume,boolean repair,String failure) {
        int request=++generation;
        waiting();
        io.execute(()->{
            try {
                try { book.online.titles(); }
                catch(Online.Problem broken) {
                    if(!repair) throw broken;
                    new Online(this).repairCatalog(book.online);
                }
                List<String> toc=books.chapters(book);
                CloudShelf.OnlinePosition remote=resume?CloudShelf.pending(this,book):null;
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    titles=toc;
                    pending=remote;
                    openingIndex=remote!=null?remote.chapter:index>=0 && index<toc.size()?index:0;
                    openingOffset=remote==null && openingIndex==index?offset:0;
                    if(failure!=null) {
                        showFailure(openingIndex,failure,()->load(openingIndex,openingOffset,null));
                    } else load(openingIndex,openingOffset,null);
                });
            } catch(IOException | RuntimeException e) {
                String reason=!repair?"请点重试，重新获取这本书的原目录。":
                        e instanceof Online.Problem?e.getMessage():"未能恢复目录，请检查网络后重试";
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    showFailure(index,reason,()->prepareOnline(index,offset,resume,true,null));
                });
            }
        });
    }

    private void pageControls(boolean visible) {
        if(!visible) menu.show(false);
        int visibility=visible?View.VISIBLE:View.GONE;
        for(View view:new View[]{bookmark,notes,download,bottom,findButton}) view.setVisibility(visibility);
        tocButton.setVisibility(visible || failedIndex>=0 && titles!=null?View.VISIBLE:View.GONE);
    }

    private void waiting() {
        recovery.clear();
        failedIndex=-1;
        openingFailure=null;
        if(page!=null) return;
        scroll.setVisibility(View.VISIBLE);
        pageControls(false);
        title.setText("读取中…");
        title.setVisibility(View.VISIBLE);
    }

    private void showFailure(int index,String reason,Runnable retry) {
        failedIndex=index;
        if(page==null) {
            scroll.setVisibility(View.GONE);
            pageControls(false);
            if(titles!=null) openingFailure=reason;
        }
        boolean catalog=titles==null;
        boolean changed=page==null && CHANGED.equals(reason);
        String address=catalog?book.online.tocUrl:book.online.loadedLink(index);
        recovery.show(page==null,changed?null:address,catalog?"本机目录已损坏":titles.get(index),reason,
                changed?()->{
                    preview=true;
                    pending=null;
                    load(index,0,null);
                }:retry,catalog?null:()->showContents(true));
    }

    private TextView footer(String s) {
        TextView t=line(s,15,GREEN,true);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private boolean extra() {return chapter>=book.linearCount;}
    private boolean earlierSlice() {
        return rendering.slice.previous>=0 && section.points[activeStop]<rendering.slice.raw(0);
    }
    private boolean laterSlice() {
        int nextStop=section.next(activeStop);
        return rendering.slice.next>=0 && (nextStop<0 || nextStop>rendering.slice.next);
    }
    private void tapPage(float x,float y) {
        if(!ready) return;
        if(menu.visible()) {menu.show(false);return;}
        float localY=y+scroll.getScrollY()-scroll.getPaddingTop()-prose.getTop();
        if(y>=scroll.getPaddingTop() && y<scroll.getHeight()-scroll.getPaddingBottom()
                && scroll.insidePage(y) && RichPage.activate(prose,x-prose.getLeft(),localY)) return;
        float fraction=x/Math.max(1,scroll.getWidth());
        if(scroll.paginated() && (fraction<.30f || fraction>.70f))
            turnPage(fraction>.70f || device.leftNext());
        else menu.show(true);
    }

    private int margin(boolean top,int height) {
        return style.verticalInset(top,height,getResources().getDisplayMetrics().density);
    }

    private void paginate(int raw,boolean last) {
        int local=raw==rendering.slice.raw(0)?0:rendering.slice.offset(raw);
        int h=scroll.getHeight();
        scroll.paginate(title,prose,rendering.full?0:margin(true,h),rendering.full?0:margin(false,h),local,last);
        restoredY=scroll.getScrollY();
        restoredOffset=last?currentOffset():Math.min(raw,page.body.length());
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code=event.getKeyCode();
        int bit=code==KeyEvent.KEYCODE_VOLUME_DOWN?1:code==KeyEvent.KEYCODE_VOLUME_UP?2:0;
        if(bit!=0) {
            // A chapter transition may finish after key-up. Consume the pair
            // only when the reader handled its initial down, never auto-repeat.
            if(event.getAction()==KeyEvent.ACTION_UP && (volumeKeys&bit)!=0) {
                volumeKeys&=~bit;
                return true;
            }
            if(event.getAction()==KeyEvent.ACTION_DOWN) {
                if(event.getRepeatCount()>0 && (volumeKeys&bit)!=0) return true;
                if(event.getRepeatCount()==0 && ready && reading && focused && activeStop>=0 &&
                        !menu.visible() && !selecting && !prose.hasSelection() &&
                        (spread!=null || scroll.paginated()) && device.volume()) {
                    volumeKeys|=bit;
                    turnPage(bit==1);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void turnPage(boolean forward) {
        if(!ready || selecting || activeStop<0) return;
        if(menu.visible()) {menu.show(false);return;}
        if(spread!=null) {swipe(forward);return;}
        if(!scroll.paginated()) return;
        if(scroll.move(forward,device.animate())) {
            jumped=true;
            completed=false;
            restoredY=scroll.getScrollY();
            restoredOffset=currentOffset();
            updateFooter();
            updateBookmark();
            return;
        }
        if(forward) {
            if(rendering.slice.next>=0) load(chapter,rendering.slice.next,null);
            else if(extra()) returnToBody();
            else if(rendering.sectionEnd>=0) load(chapter,rendering.sectionEnd,null);
            else if(chapter+1<book.linearCount) load(chapter+1,0,null);
            else new AlertDialog.Builder(this).setTitle("已经是最后一页")
                    .setPositiveButton("标为读完",(d,i)->{ completed=true; jumped=true; finish(); })
                    .setNegativeButton("继续阅读",null).show();
        } else {
            if(rendering.slice.previous>=0) loadTail(chapter,rendering.slice.previous);
            else if(rendering.sectionStart>0) loadTail(chapter,rendering.sectionStart-1);
            else if(!extra() && chapter>0) loadTail(chapter-1,LAST_STOP);
            else message("已经是第一页");
        }
    }

    private void loadTail(int index,int position) {
        load(index,position,null,"",false,singlePage,false,null,null,true);
    }

    private void updateProgress(int slot) {
        String label=extra()?"附页":(section.first+slot)+" / "+section.total+" 章";
        if(scroll.paginated() && !rendering.full) {
            ReaderSlice slice=rendering.slice;
            if(slice.previous<0 && slice.next<0)
                label+="  ·  "+scroll.number()+" / "+scroll.total()+" 页";
            else {
                int seen=slice.rawEnd(scroll.end());
                label+="  ·  "+Math.min(100,100L*seen/Math.max(1,page.body.length()))+"%";
            }
        }
        displayProgress(label);
    }

    private void displayProgress(String label) {
        boolean canSwitch=!extra() && (spread!=null || scroll.paginated());
        menu.progress.setClickable(canSwitch);
        if(canSwitch && device.whole() && reading) {
            label=pageIndex.show(this,books,book,titles,navigation,images,style,device.simplified(),
                    scroll,chapter,rendering,spread,this::updateFooter);
        } else if(!canSwitch) pageIndex.pause();
        if(!label.contentEquals(menu.progress.getText())) menu.progress.setText(label);
    }

    private void updateFooter() {
        if(!ready || prose.getLayout()==null) return;
        if(spread!=null) {
            displayProgress(extra()?"附页":spread.label(book.linearCount));
            if(activeStop>=0) return;
            activeStop=0;
            boolean back=!extra() && spread.first>0;
            previous.setText("上一页");
            previous.setEnabled(back);
            previous.setAlpha(back?1:.35f);
            next.setText(extra()?"返回正文":spread.last+1<book.linearCount?"下一页":"读完");
            count.setText(extra()?"附页":spread.label(book.linearCount));
            action(count,count.getText()+"，切换单页或自动跨页",this::chooseLayout);
            return;
        }
        int slot=section.slot(readingOffset());
        updateProgress(slot);
        if(slot==activeStop) return;
        activeStop=slot;
        boolean more=earlierSlice() || !extra() && (slot>0 || chapter>0);
        previous.setEnabled(more);
        previous.setAlpha(more?1:.35f);
        previous.setText(earlierSlice() || extra()?"上一段":"上一章");
        next.setText(laterSlice()?"下一段":extra()?"返回正文":
                section.next(slot)>=0 || chapter+1<book.linearCount?"下一章":"读完");
        count.setText(extra()?"附页":(section.first+slot)+" / "+section.total+" 章");
    }

    private void step(boolean forward) {
        if(!ready || activeStop<0) return;
        if(spread!=null) {
            if(extra()) {if(forward) returnToBody();return;}
            int index=spread.adjacent(forward);
            if(index>=book.linearCount) {
                chapter=spread.last;
                completed=true;
                jumped=true;
                finish();
            } else if(index>=0) load(index,forward?0:LAST_STOP,null);
            return;
        }
        if(forward) {
            int nextStop=section.next(activeStop);
            if(laterSlice()) load(chapter,rendering.slice.next,null);
            else if(extra()) returnToBody();
            else if(nextStop>=0) load(chapter,nextStop,null);
            else if(chapter+1<book.linearCount) load(chapter+1,0,null);
            else {completed=true;jumped=true;finish();}
        } else {
            if(earlierSlice()) load(chapter,rendering.slice.previous,null);
            else if(activeStop>0) load(chapter,section.points[activeStop-1],null);
            else if(!extra() && chapter>0) load(chapter-1,LAST_STOP,null);
        }
    }

    private void returnToBody() {
        if(bodyReturn==null) finish();
        else load(bodyReturn[0],bodyReturn[1],null);
    }

    private void chooseLayout() {
        if(!ready || spread==null) return;
        PageSpread frame=spread;
        if(frame.paired()) {
            new AlertDialog.Builder(this).setTitle("切换为单页阅读")
                .setItems(new String[]{"左页 · 第 "+(frame.left+1)+" 页","右页 · 第 "+(frame.right+1)+" 页"},
                    (d,i)->{if(spread==frame) setLayout(i==0?frame.left:frame.right,true);})
                .setNegativeButton("保留跨页",null).show();
        } else {
            new AlertDialog.Builder(this).setTitle("页面显示")
                .setSingleChoiceItems(new String[]{"自动跨页","单页阅读"},singlePage?1:0,(d,i)->{
                    d.dismiss();
                    if(spread==frame && (i==1)!=singlePage) setLayout(chapter,i==1);
                }).setNegativeButton("取消",null).show();
        }
    }

    private void setLayout(int index,boolean single) {
        if(ready && spread!=null) load(index,0,null,"",false,single);
    }

    private void swipe(boolean forward) {
        int to=spread.adjacent(forward);
        // A swipe past the last spread must not silently mark the book as finished.
        if(!extra() && to>=0 && to<book.linearCount) step(forward);
    }

    // A spread has one bitmap but two independent positions in the book.
    private void focusPage(int index) {
        if(chapter==index) return;
        chapter=index;
        page=new TxtPosition(book.id,book.spine(index),titles.get(index),page.raw,true,true);
        jumped=true;
    }

    private void fixedGestures() {
        GestureDetector detector=new GestureDetector(this,new GestureDetector.SimpleOnGestureListener() {
            private boolean current(MotionEvent e) {
                return e!=null && ready && spread!=null && !isFinishing() && !isDestroyed()
                        && e.getDownTime()>=pageReadyAt;
            }
            @Override public boolean onDown(MotionEvent e) {return true;}
            @Override public boolean onDoubleTap(MotionEvent e) {
                if(current(e)) setLayout(spread.pageAt(e.getX()),!singlePage);
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if(!current(e)) return false;
                if(menu.visible()) {menu.show(false);return true;}
                JSONObject target=spread.hit(e.getX(),e.getY());
                if(target!=null) {
                    int physical=target.optInt("spine",-1);
                    if(physical>=0) {
                        focusPage(spread.pageAt(e.getX()));
                        link(physical,target.optString("fragment",""));
                    }
                } else if(e.getX()<spread.width*.24 || e.getX()>spread.width*.76) {
                    swipe((e.getX()>spread.width/2f)!=spread.rtl);
                } else menu.show(true);
                return true;
            }
            @Override public boolean onFling(MotionEvent start,MotionEvent end,float vx,float vy) {
                if(!current(start)) return false;
                float dx=end.getX()-start.getX(),dy=end.getY()-start.getY();
                if(Math.abs(dx)>Math.max(dp(32),Math.abs(dy)*1.25f)) swipe((dx<0)!=spread.rtl);
                return true;
            }
        });
        detector.setIsLongpressEnabled(false);
        prose.setOnTouchListener((v,e)->{
            detector.onTouchEvent(e);
            return true;
        });
    }

    private void restoreVisual() {
        if(!ready || !restore.isEnabled()) return;
        int index=chapter,request=generation;
        restore.setEnabled(false);
        restore.setText("检查中");
        images.download(()->{
            String notice;
            boolean restored=false;
            try {
                restored=book.online.refreshVisual(this,index);
                notice=restored?"已重新检查插图和脚注":"原文已变化，保留本机章节";
            } catch(IOException unavailable) {
                notice="暂时无法检查，已保留本机章节";
            }
            boolean reload=restored;
            String label=notice;
            runOnUiThread(()->{
                if(request!=generation || isFinishing() || isDestroyed()) return;
                restore.setText("补图");
                restore.setEnabled(true);
                message(label);
                if(reload) load(index,readingOffset(),null,"",false,singlePage,true);
            });
        });
    }

    private void showDownloadState() {
        download.setImageResource(book.temporary?R.drawable.ic_cloud_download:R.drawable.ic_cloud_saved);
        download.setContentDescription(book.temporary?"下载到本机":"已下载");
    }

    private void keepBook() {
        if(book.online!=null) {
            if(ready) {
                downloads=DownloadPanel.open(this,book,chapter);
                downloads.setOnDismissListener(dialog->{
                    if(reading && ready && !isFinishing() && !isDestroyed()) {
                        pageIndex.retryMissing();
                        updateFooter();
                    }
                });
            }
            else message("章节加载中，请稍后再试");
            return;
        }
        if(!book.temporary) {message("已下载，可离线阅读");return;}
        // The cloud copy is already indexed. Pin it without another network request.
        books.keep(book);
        for(Books.Book current:books.list()) {
            if(book.id.equals(current.id) && !current.temporary && !current.cloud) {
                book=current;
                showDownloadState();
                message("已保存到本机，可离线阅读");
                return;
            }
        }
        message("保存失败，请稍后重试");
    }

    @Override public void note(String text) {
        if(!ready || isFinishing()) return;
        TextView body=label(text,17,INK,false);
        body.setTextIsSelectable(true);
        body.setLineSpacing(dp(3),1.15f);
        body.setPadding(dp(22),dp(12),dp(22),dp(12));
        ScrollView box=new ScrollView(this) {
            @Override protected void onMeasure(int width,int height) {
                int limit=getResources().getDisplayMetrics().heightPixels/3;
                if(MeasureSpec.getMode(height)!=MeasureSpec.UNSPECIFIED) limit=Math.min(MeasureSpec.getSize(height),limit);
                super.onMeasure(width,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));
            }
        };
        box.addView(body,FULL,AUTO);
        new AlertDialog.Builder(this).setTitle("注释").setView(box).setPositiveButton("关闭",null).show();
    }

    @Override public void link(int spine,String fragment) {
        if(ready && !isFinishing()) load(book.logical(spine),0,null,fragment,true);
    }

    @Override public void onBackPressed() {
        if(menu.visible()) menu.show(false);
        else if(ready && find!=null && find.origin!=null) showFind(null);
        else if(ready && extra()) returnToBody();
        else if(ready && !history.isEmpty()) {
            int[] ref=history.pop();
            load(ref[0],ref[1],null);
        } else finish();
    }

    private record FindState(ReaderFind scan,String input,boolean resume) {}
    private record ReaderState(String id,String account,FindState find,ReaderNotesPanel.State state,
                               boolean resumeNotes,boolean exporting,ReaderThemePanel.State theme,WordPanel.State word) {}
    private record FindJump(ReaderFind scan,int index,ReaderFind.Hit hit,ReaderFind.Origin origin) {}
    private ReaderFind find;
    private ReaderFindPanel panel;
    private String draft;
    private boolean resumeScan;
    private View findBar,findButton;
    private TextView older,newer,results;

    private void addFindBar(LinearLayout root) {
        LinearLayout bar=row();
        findBar=bar;
        older=footer("上一处");
        newer=footer("下一处");
        results=footer("结果");
        TextView back=footer("返回原处"),leave=footer("×");
        action(older,null,()->chooseHit(find.selected-1));
        action(newer,null,()->chooseHit(find.selected+1));
        action(results,"查找结果",()->showFind(null));
        action(back,null,()->{
            if(!ready || find==null || find.origin==null) return;
            var start=find.origin;
            load(start.chapter(),start.offset(),null,"",false,singlePage,false,
                    new FindJump(find,-1,null,start));
        });
        leave.setTextSize(22);
        action(leave,"结束查找",()->{if(ready) clearFind();});
        for(TextView v:new TextView[]{older,results,newer,back}) {
            v.setAutoSizeTextTypeUniformWithConfiguration(10,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            add(bar,v,0,dp(50),v==results?1.55f:v==back?1.3f:1);
        }
        bar.addView(leave,dp(44),dp(50));
        bar.setVisibility(View.GONE);
        root.addView(bar);
    }

    private void updateFindBar() {
        boolean show=find!=null && find.origin!=null;
        findBar.setVisibility(show?View.VISIBLE:View.GONE);
        menu.searching(show);
        if(!show) return;
        int i=find.selected,n=find.hits.size();
        older.setEnabled(i>0);
        newer.setEnabled(i>=0 && i+1<n);
        older.setAlpha(older.isEnabled()?1f:.4f);
        newer.setAlpha(newer.isEnabled()?1f:.4f);
        results.setText(i<0?"查找结果":"结果 "+(i+1)+"/"+n);
    }

    private void refreshFind() {
        if(panel!=null) panel.refresh();
    }
    private void startFind(String text) {
        find.start(text,this::refreshFind);
        if(find.origin!=null) {updateFindBar();displayMarks(readMarks());}
    }
    private void showFind(String query) {
        if(!ready || extra() || panel!=null || !reading || isFinishing() || isDestroyed()) return;
        if(find==null || !find.belongs(this,book)) find=new ReaderFind(this,book,titles);
        panel=new ReaderFindPanel(this,find,titles,find.selected,new ReaderFindPanel.Actions() {
            @Override public void start(String text) {startFind(text);}
            @Override public void resume() {find.resume(BookActivity.this::refreshFind);}
            @Override public void stop() {find.stop();refreshFind();}
            @Override public void choose(int i) {chooseHit(i);}
            @Override public void close() {panel=null;find.stop();}
        });
        panel.show();
        if(query!=null) {
            panel.input(query);
            startFind(query);
        } else {
            if(draft!=null) panel.input(draft);
            if(find.pausedForHit || resumeScan) find.resume(this::refreshFind);
        }
        draft=null;
        resumeScan=find.pausedForHit=false;
    }

    private void chooseHit(int i) {
        if(!ready || find==null || i<0 || i>=find.hits.size()) return;
        if(panel!=null) {panel.dismiss();panel=null;}
        find.pausedForHit|=find.running;
        find.stop();
        ReaderFind.Hit hit=find.hits.get(i);
        var origin=find.origin==null?
                new ReaderFind.Origin(chapter,readingOffset(),page.document,completed):find.origin;
        load(hit.chapter(),hit.start(),null,"",false,singlePage,false,new FindJump(find,i,hit,origin));
    }

    private void clearFind() {
        if(find==null) return;
        find.stop();
        if(panel!=null) {panel.dismiss();panel=null;}
        boolean highlight=find.selected>=0;
        find=null;
        draft=null;
        resumeScan=false;
        updateFindBar();
        if(highlight && ready) displayMarks(readMarks());
    }

    private void findFailed(int request,FindJump jump) {
        runOnUiThread(()->{
            if(request!=generation || isDestroyed() || isFinishing()) return;
            ready=true;
            trackReading();
            activeStop=-1;
            updateFooter();
            if(jump.hit()==null) {
                message("原位置的正文已变化或不可用，已保留当前页");
                return;
            }
            String query=find.query;
            var origin=find.origin;
            clearFind();
            find=new ReaderFind(this,book,titles);
            find.origin=origin;
            updateFindBar();
            draft=query;
            message("正文已变化或不可用，请重新查找");
            showFind(null);
        });
    }

    // Keep searches in memory only. The retained scan owns an application
    // context, no views, and is stopped before the old window is discarded.
    @Override public Object onRetainNonConfigurationInstance() {
        ReaderThemePanel.State theme=themes.state();
        if(book==null || find==null && !resumeNotes && theme==null && word==null) return null;
        return new ReaderState(book.id,DavAccount.get(this).id,find==null?null:new FindState(find,draft,resumeScan),
                noteState,resumeNotes,exportingNotes,theme,word);
    }

    private void applyStyle(ReadingStyle next) {
        if(next.equals(style) || !ready || spread!=null || rendering.full) return;
        // Capture the original text offset before any change to line wrapping.
        // savePosition is a no-op if we have not moved since the last restore.
        savePosition();
        load(chapter,readingOffset(),null,"",false,singlePage,true,null,next);
    }

    private void load(int index,int position,Marks.Entry target) {
        load(index,position,target,"",false);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow) {
        load(index,position,target,fragment,follow,singlePage);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single) {
        load(index,position,target,fragment,follow,single,false);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single,
                      boolean refresh) {
        load(index,position,target,fragment,follow,single,refresh,null);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single,
                      boolean refresh,FindJump jump) {
        load(index,position,target,fragment,follow,single,refresh,jump,null);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single,
                      boolean refresh,FindJump jump,ReadingStyle changed) {
        load(index,position,target,fragment,follow,single,refresh,jump,changed,false);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single,
                      boolean refresh,FindJump jump,ReadingStyle changed,boolean tail) {
        if(index<0 || titles!=null && index>=titles.size()) {message("章节不存在");return;}
        int request=++generation;
        if(recovery!=null) waiting();
        CloudShelf.OnlinePosition remote=page==null && pending!=null && pending.chapter==index?pending:null;
        Runnable retry=()->load(index,position,target,fragment,follow,single,refresh,null,changed,tail);
        scroll.removeCallbacks(resizePage);
        boolean fixed=book.fixed(index);
        boolean reflow=changed!=null;
        boolean simplify=device.simplified(),paging=device.pages();
        ReadingStyle layoutStyle=reflow?changed:style;
        boolean reuse=jump==null && !fixed && (!refresh || reflow) && page!=null && chapter==index;
        boolean openingExtra=index>=book.linearCount;
        if(openingExtra && page!=null && !extra()) savePosition();
        int[] origin=page!=null && !extra() && (follow || openingExtra)?new int[]{chapter,readingOffset()}:null;
        int width=scroll.getWidth(),height=scroll.getHeight();
        int inset=layoutStyle.inset(this,width);
        float size=layoutStyle.em(this);
        menu.show(false);
        ready=false;
        trackReading();
        count.setText("读取中");
        io.execute(()->{
            try {
                List<String> toc=titles==null?books.chapters(book):titles;
                JSONArray nav=titles==null && book.rich?books.navigation(book):navigation;
                int[] levels=titles==null && book.rich && (nav==null || nav.length()==0)?books.depths(book):depths;
                String name=toc.get(index);
                if(jump!=null) jump.scan.verify();
                JSONObject doc=jump!=null && book.online!=null?ReaderFind.cached(this,book,index):
                        reuse?data:fixed?books.page(book,index,width,height,single):
                        (book.rich || book.online!=null)?books.page(book,index):new JSONObject();
                if(doc==null) throw new IOException("没有缓存正文");
                PageSpread frame=fixed?new PageSpread(doc,index,book.count,book.linearCount,width,height):null;
                String raw=reuse?page.raw:(book.rich || book.online!=null)?doc.getString("text"):books.read(book,index);
                TxtPosition p=reuse?page:new TxtPosition(book.id,book.address(index),name,raw,book.rich,fixed);
                if(jump!=null && (jump.hit!=null?!ReaderFind.valid(jump.hit,p,doc):
                        !jump.origin.document().equals(p.document) || p.bytes(position)<0))
                    throw new IOException("正文已变化");
                ChapterStops outline=stops==null?new ChapterStops(book.linearCount,nav,book::logical):stops;
                ChapterStops.Section part=reuse?section:outline.resolve(index,p,doc);
                int[] located=remote==null?null:Books.locateLoaded(book,index,remote.anchor,p);
                String trail=remote==null?null:ResumeTrail.capture(BookActivity.this,remote.account,
                        books,book,remote.anchor,located);
                int at=remote!=null?(located==null?-1:located[1]):
                        fixed?0:target!=null?target.locate(p):!fragment.isEmpty()?RichPage.anchor(doc,p,fragment):
                        position==LAST_STOP?(tail?p.body.length():part.last()):position;
                if(at<0) {
                    loadFailed(request,index,retry,remote!=null?CHANGED:
                            target==null?"没有找到链接位置":"正文已变化，无法准确定位");
                    return;
                }
                OnlineArt.Image[] paths=book.online==null?new OnlineArt.Image[0]:OnlineArt.resolve(this,book.online,doc,false);
                RichPage view=new RichPage(p,doc,at,name,width,height,inset,size,images,this,part,paths,layoutStyle);
                String heading=view.heading,caption=name;
                if(simplify && !view.full) {
                    heading=Lexicon.readerText(this,heading);
                    caption=Lexicon.readerText(this,name);
                }
                String displayTitle=heading,headerTitle=caption;
                CharSequence display=view.displayedText(this,simplify);
                List<Marks.Entry> saved=readMarks();
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    if(fixed && (width!=scroll.getWidth() || height!=scroll.getHeight())) {
                        load(index,position,target,fragment,follow,single,refresh,jump,changed,tail);
                        return;
                    }
                    if(openingExtra && origin!=null) bodyReturn=origin;
                    else if(origin!=null) {
                        if(history.size()==32) history.removeLast();
                        history.push(origin);
                    }
                    if(!openingExtra) {
                        boolean returning=bodyReturn!=null && bodyReturn[0]==index && bodyReturn[1]==at;
                        if(!refresh && page!=null && !returning && (!fixed || index!=chapter)) {jumped=true;completed=false;}
                        bodyReturn=null;
                    }
                    if(jump!=null) {
                        if(jump.hit==null) {
                            completed=jump.origin.completed();
                            find.origin=null;
                        } else find.origin=jump.origin;
                        find.selected=jump.index;
                    } else if(page!=null && find!=null && find.origin!=null && !refresh) {
                        clearFind();
                    }
                    if(fixed && single!=singlePage) {
                        singlePage=single;
                        prefs.edit().putBoolean("single:"+book.id,single).apply();
                        message(single?"单页阅读":"自动跨页");
                    }
                    if(fixed && spread==null) {
                        prose.setTextIsSelectable(false);
                        fixedGestures();
                    } else if(!fixed && spread!=null) {
                        prose.setTextIsSelectable(true);
                        prose.setOnTouchListener(null);
                        count.setOnClickListener(null);
                        count.setClickable(false);
                        count.setForeground(null);
                        count.setContentDescription(null);
                    }
                    if(recovery!=null && page==null) {
                        pageControls(true);
                        if(remote==null && index!=book.chapter && !preview) { jumped=true; completed=false; }
                    }
                    spread=frame;
                    page=p;
                    data=doc;
                    stops=outline;
                    section=part;
                    if(!reflow) images.cancelDownload();
                    if(restore!=null) {
                        restore.setEnabled(true);
                        restore.setText("补图");
                        restore.setVisibility(doc.optBoolean("canRefresh")?View.VISIBLE:View.GONE);
                    }
                    rendering=view;
                    displayContent=display;
                    scroll.configure(paging || view.full,fixed);
                    menu.content(headerTitle,view.full || fixed,simplify);
                    menu.navigation.setVisibility(fixed || openingExtra || !paging && !view.full?View.VISIBLE:View.GONE);
                    titles=toc;
                    depths=levels;
                    navigation=nav;
                    chapter=index;
                    findButton.setVisibility(extra()?View.GONE:View.VISIBLE);
                    updateFindBar();
                    title.setText(displayTitle);
                    title.setVisibility(view.heading.isEmpty()?View.GONE:View.VISIBLE);
                    titleGap.setVisibility(view.heading.isEmpty()?View.GONE:View.INVISIBLE);
                    style=layoutStyle;
                    typography.setVisibility(fixed || view.full?View.GONE:View.VISIBLE);
                    if(fixed || view.full) {
                        contents.setPadding(0,0,0,0);
                        prose.setTypeface(android.graphics.Typeface.DEFAULT);
                        prose.setTextSize(19);
                        prose.setLineSpacing(0,1);
                    } else {
                        // Reserve enough trailing space for an exact, top-aligned short final page.
                        contents.setPadding(inset,margin(true,height)-scroll.getPaddingTop(),inset,
                                paging?height:margin(false,height)-scroll.getPaddingBottom());
                        title.setTextSize(Math.max(20,style.size()*1.26f));
                        style.applyTo(prose);
                    }
                    displayMarks(saved);
                    prose.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            prose.getViewTreeObserver().removeOnPreDrawListener(this);
                            if(request!=generation || isDestroyed() || isFinishing()) return true;
                            Layout layout=prose.getLayout();
                            int local=at==view.slice.raw(0)?0:view.slice.offset(at);
                            int line=layout.getLineForOffset(local);
                            if(!fixed && (paging || view.full)) paginate(at,tail);
                            else {
                                scroll.scrollTo(0,local==0?0:prose.getTop()+layout.getLineTop(line));
                                restoredY=scroll.getScrollY();
                                restoredOffset=Math.min(at,page.body.length());
                            }
                            ready=true;
                            if(book.online!=null) pageIndex.retryMissing();
                            pageReadyAt=SystemClock.uptimeMillis();
                            trackReading();
                            activeStop=-1;
                            updateFooter();
                            updateBookmark();
                            refreshPendingMarks();
                            if(book.online!=null) {
                                // A force-stop skips onPause. Checkpoint only a successful,
                                // visible jump; inspecting or downloading never counts as reading.
                                pending=null;
                                if(remote!=null && remote.display(BookActivity.this,books,book,located,trail))
                                    completed=located[2]==100;
                                if(reading) book.online.displayed(BookActivity.this,chapter);
                                if(jumped && reading) savePosition();
                                if(reflow) loadPictures(view,false);
                                else if(jump==null && (find==null || find.origin==null && draft==null)) retryPictures(view);
                            }
                            if(draft!=null) showFind(null);
                            else reopenNotes();
                            if(reading && !fixed && !view.full) themes.resume();
                            reopenWord();
                            if(fixed && (width!=scroll.getWidth() || height!=scroll.getHeight())) scroll.post(resizePage);
                            return true;
                        }
                    });
                });
            } catch(IOException | JSONException | RuntimeException e) {
                if(jump!=null) {findFailed(request,jump);return;}
                loadFailed(request,index,retry,e instanceof Online.Problem || e instanceof Dav.Problem ? e.getMessage() :
                        book.online!=null?"章节读取失败，请检查网络或缓存":"章节读取失败，请检查本机副本");
            }
        });
    }

    @Override public void retryPictures(RichPage view) {
        loadPictures(view,true);
    }

    private void loadPictures(RichPage view,boolean fetch) {
        if(view!=rendering || isFinishing() || isDestroyed()) return;
        if(data.optBoolean("canRefresh")) return;
        if(!view.beginDownload()) return;
        JSONObject doc=data;
        prose.invalidate();
        Runnable load=()->{
            OnlineArt.resolve(this,book.online,doc,fetch,(i,file)->{
                if(!file.ready() && !file.limited()) return;
                Runnable apply=view.preparePicture(images,i,file,prose);
                if(apply!=null) runOnUiThread(()->applyPicture(view,apply));
            });
            runOnUiThread(()->{
                if(view==rendering && !isFinishing() && !isDestroyed()) view.endDownload(prose);
            });
        };
        if(fetch) images.download(load);
        else images.afterDownload(load);
    }

    private void applyPicture(RichPage view,Runnable apply) {
        if(view!=rendering || isFinishing() || isDestroyed()) return;
        // Hold the first visible line still when pictures above it grow.
        // Do not navigate or save a new progress record.
        Layout layout=prose.getLayout();
        int y=scroll.getScrollY();
        int anchor=scroll.paginated()?readingOffset():-1;
        int line=layout==null?0:layout.getLineForVertical(Math.max(0,y-prose.getTop()));
        int before=line==0?0:layout.getLineTop(line);
        int oldHeight=layout==null?0:layout.getHeight();
        apply.run();
        // DynamicLayout can keep the following paragraph in a cached block at
        // its old Y after a tapped placeholder grows. Rebuild this slice while
        // retaining selections and all highlight, footnote and picture spans.
        if(layout==null || oldHeight!=layout.getHeight())
            prose.setTextKeepState(new SpannableString(prose.getText()),TextView.BufferType.SPANNABLE);
        prose.requestLayout();
        prose.invalidate();
        prose.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                prose.getViewTreeObserver().removeOnPreDrawListener(this);
                if(view!=rendering || prose.getLayout()==null) return true;
                Layout now=prose.getLayout();
                if(scroll.paginated()) {
                    paginate(y==scroll.getScrollY() && anchor>=0?anchor:readingOffset(),false);
                } else if(line>0 && line<now.getLineCount() && y==scroll.getScrollY()) {
                    scroll.scrollBy(0,now.getLineTop(line)-before);
                    if(y==restoredY) restoredY=scroll.getScrollY();
                }
                updateBookmark();
                updateFooter();
                return true;
            }
        });
    }

    private void loadFailed(int request,int index,Runnable retry,String reason) {
        runOnUiThread(()->{
            if(request!=generation || isDestroyed() || isFinishing()) return;
            if(recovery!=null) showFailure(index,reason,retry);
            else message(reason);
            if(page==null) {
                if(recovery==null) finish();
                return;
            }
            if(restore!=null) {restore.setText("补图");restore.setEnabled(true);}
            ready=true;
            trackReading();
            activeStop=-1;
            updateFooter();
        });
    }

    private List<Marks.Entry> readMarks() {
        try { return Marks.list(this,book.id); }
        catch(JSONException invalid) {
            runOnUiThread(()->message("批注读取失败"));
            return new ArrayList<>();
        }
    }

    // A slow WebDAV response can arrive after the first page has been
    // displayed. Update the spans in place, without navigating or reloading.
    private void refreshPendingMarks() {
        if(!marksPending || !reading || !ready || selecting || isFinishing() || isDestroyed()) return;
        marksPending=false;
        int version=marksVersion,opening=generation;
        io.execute(()->{
            var latest=readMarks();
            runOnUiThread(()->{
                if(!reading || version!=marksVersion || isFinishing() || isDestroyed()) return;
                if(!ready || selecting || generation!=opening) {
                    marksPending=true;
                    if(generation!=opening) refreshPendingMarks();
                    return;
                }
                displayMarks(latest);
                if(noteList!=null) noteList.refresh(ReaderNotes.items(book,titles,latest));
            });
        });
    }

    private void localMarks(List<Marks.Entry> marks) {
        marksVersion++;
        marksPending=false;
        displayMarks(marks);
    }

    private void displayMarks(List<Marks.Entry> marks) {
        bookmarks.clear();
        anchors.clear();
        ReaderSlice slice=rendering.slice;
        SpannableString text=new SpannableString(displayContent);
        for(Marks.Entry entry:marks) {
            if(spread!=null) {
                if(entry.bookmark() && (entry.index==book.spine(spread.first) ||
                        entry.index==book.spine(spread.last))) bookmarks.add(entry);
                continue;
            }
            if(!entry.chapter.equals(page.chapter)) continue;
            int from=entry.locate(page);
            if(from<0) continue;
            if(entry.bookmark()) {
                from=slice.bookmark(from);
                if(!slice.contains(from)) continue;
                bookmarks.add(entry);
                anchors.add(from);
            } else if(page.body.startsWith(entry.quote,from)) {
                int to=slice.endOffset(from+entry.quote.length());
                from=slice.offset(from);
                if(to<=from) continue;
                text.setSpan(new UnderlineSpan(),from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if(!entry.note.isEmpty()) text.setSpan(new BackgroundColorSpan(0xffffeac7),
                        from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        if(find!=null && find.selected>=0) {
            var hit=find.hits.get(find.selected);
            if(hit.chapter()==chapter && hit.document().equals(page.document) && slice.contains(hit.start())) {
                int from=slice.offset(hit.start()),to=slice.endOffset(hit.end());
                if(to>from) text.setSpan(new BackgroundColorSpan(0xff8adbc4),from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        prose.setText(text);
        if(ready) prose.post(this::updateBookmark);
    }

    private int currentOffset() {
        if(spread!=null) return 0;
        if(scroll.paginated()) return rendering.slice.raw(scroll.start());
        Layout layout=prose.getLayout();
        int y=scroll.getScrollY()-prose.getTop();
        return rendering.slice.raw(y<=0?0:layout.getLineStart(layout.getLineForVertical(y)));
    }

    // At the end of a short shared spine, ScrollView may clamp the scroll to
    // a point before the requested chapter. Keep the user's actual destination.
    private int readingOffset() {
        if(spread!=null) return 0;
        if(scroll.getScrollY()==restoredY) return restoredOffset;
        int offset=currentOffset();
        if(scroll.getScrollY()>0 && rendering.slice.next<0 && !scroll.canScrollVertically(1))
            offset=Math.max(offset,section.last());
        return offset;
    }

    private void updateBookmark() {
        if(!ready || prose.getLayout()==null) return;
        Layout layout=prose.getLayout();
        int from=currentOffset();
        int y=scroll.getScrollY()-prose.getTop()+scroll.textHeight()-1;
        int to=rendering.slice.rawEnd(scroll.paginated()?scroll.end():layout.getLineEnd(layout.getLineForVertical(y)));
        Marks.Entry found=spread!=null && !bookmarks.isEmpty()?bookmarks.get(0):null;
        for(int i=0;i<anchors.size();i++) {
            int at=anchors.get(i);
            if(at>=from && (at<to || at==to && to==page.body.length())) {
                found=bookmarks.get(i);
                break;
            }
        }
        if(found==visibleBookmark) return;
        visibleBookmark=found;
        menu.marked(found!=null);
    }

    private void toggleBookmark() {
        if(!ready || prose.getLayout()==null) return;
        if(spread!=null && spread.paired()) {
            PageSpread frame=spread;
            String[] choices={bookmarkChoice(frame.left,"左页"),bookmarkChoice(frame.right,"右页")};
            new AlertDialog.Builder(this).setTitle("书签").setItems(choices,(d,i)->{
                if(!ready || spread!=frame) return;
                int index=i==0?frame.left:frame.right;
                focusPage(index);
                Marks.Entry saved=fixedBookmark(index);
                if(saved==null) saveMark(0,0,"");
                else delete(saved);
            }).setNegativeButton("取消",null).show();
            return;
        }
        updateBookmark();
        if(visibleBookmark!=null) delete(visibleBookmark);
        else {
            int from=currentOffset();
            saveMark(from,from,"");
        }
    }

    private Marks.Entry fixedBookmark(int index) {
        for(Marks.Entry entry:bookmarks) if(entry.index==book.spine(index)) return entry;
        return null;
    }

    private String bookmarkChoice(int page,String side) {
        return side+" · 第 "+(page+1)+" 页　"+(fixedBookmark(page)==null?"添加书签":"移除书签");
    }

    private boolean saveMark(int from,int to,String note) {
        try {
            boolean added=Marks.add(this,book.id,page,from,to,note);
            localMarks(readMarks());
            message(!added?"已保存过这条批注":from==to?"已添加书签":note.isEmpty()?"已划线":"笔记已保存");
            return true;
        } catch(JSONException invalid) {
            message("批注已变更".equals(invalid.getMessage())?"该段已有新笔记，请从笔记列表查看":
                    "无法保存批注，请检查内容长度和批注数量");
            return false;
        }
    }

    private void delete(Marks.Entry entry) {
        try {
            Marks.remove(this,book.id,entry);
            localMarks(readMarks());
            message(entry.bookmark()?"已移除书签":"已删除批注");
        } catch(JSONException invalid) { message("无法删除批注"); }
    }

    private void reopenWord() {
        if(word!=null && lookup==null && reading && ready && !isFinishing())
            lookup=new WordPanel(this,word,()->{lookup=null;word=null;});
    }

    private void lookupWord(ActionMode mode,int from,int to) {
        CharSequence text=prose.getText();
        if(to-from>80) {message("请选择较短的词语");return;}
        String selected=text.subSequence(from,to).toString().trim();
        if(selected.isEmpty() || selected.indexOf('\ufffc')>=0 || selected.indexOf('\n')>=0) {
            message("请选择一行内的文字");return;
        }
        // Use visible text so image and footnote placeholders are never saved as prose.
        int start=from,end=to;
        while(start>0 && from-start<78 && text.charAt(start-1)!='\n' && text.charAt(start-1)!='\ufffc') start--;
        while(end<text.length() && end-to<192 && text.charAt(end)!='\n' && text.charAt(end)!='\ufffc') end++;
        if(start<from && Character.isLowSurrogate(text.charAt(start))) start++;
        if(end>to && Character.isHighSurrogate(text.charAt(end-1))) end--;
        String before=new StringBuilder(text.subSequence(start,from)).reverse().toString();
        before=new StringBuilder(Lexicon.clip(before,78)).reverse().toString();
        String after=Lexicon.clip(text.subSequence(to,end).toString(),192);
        String example=(before+text.subSequence(from,to)+after).trim();
        mode.finish();
        word=new WordPanel.State(this,selected,after,example,book.title);
        reopenWord();
    }

    private final class Selection implements ActionMode.Callback {
        private static final int HIGHLIGHT=101, NOTE=102, FIND=103, LOOKUP=104;
        @Override public boolean onCreateActionMode(ActionMode mode,Menu menu) {
            selecting=true;
            menu.add(0,HIGHLIGHT,0,"划线").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            menu.add(0,NOTE,1,"写笔记").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            if(!extra()) menu.add(0,FIND,2,"查全书").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            menu.add(0,LOOKUP,3,"查词").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            return true;
        }
        @Override public boolean onPrepareActionMode(ActionMode mode,Menu menu) { return false; }
        @Override public void onDestroyActionMode(ActionMode mode) {
            selecting=false;
            prose.post(BookActivity.this::refreshPendingMarks);
        }
        @Override public boolean onActionItemClicked(ActionMode mode,MenuItem item) {
            if(item.getItemId()!=HIGHLIGHT && item.getItemId()!=NOTE && item.getItemId()!=FIND && item.getItemId()!=LOOKUP) return false;
            int a=prose.getSelectionStart(),b=prose.getSelectionEnd();
            int from=Math.min(a,b),to=Math.max(a,b);
            if(!ready || from<0 || to<=from || to>prose.length()) return true;
            if(item.getItemId()==LOOKUP) { lookupWord(mode,from,to);return true; }
            if(item.getItemId()==FIND) {
                String query=rendering.slice.text.substring(from,to).trim();
                if(query.isEmpty() || query.length()>ReaderFind.MAX_QUERY || query.indexOf('\ufffc')>=0) {
                    message("请选择不超过 128 个字符的正文");
                    return true;
                }
                mode.finish();
                showFind(query);
                return true;
            }
            from=rendering.slice.raw(from);
            to=rendering.slice.rawEnd(to);
            if(to<=from) {message("请选择正文文字");return true;}
            if(page.bytes(to)-page.bytes(from)>2048) {
                message("选中文字太长，请缩短后重试");
                return true;
            }
            boolean write=item.getItemId()==NOTE;
            mode.finish();
            if(write) editNote(from,to);
            else saveMark(from,to,"");
            return true;
        }
    }

    private void editNote(int from,int to) {
        try {
            var entry=Marks.selection(Marks.list(this,book.id),page,from,to);
            noteState=ReaderNotesPanel.State.writing(page,from,to,entry);
            showMarks();
        } catch(JSONException ambiguous) {
            message("该选区的批注需要单独查看，请在笔记列表中选择");
            showMarks();
        }
    }

    private ReaderNotesPanel noteList;
    private ReaderNotesPanel.State noteState;
    private boolean resumeNotes,exportingNotes;
    private int notesRequest;

    void notesExported(boolean sameOwner) {
        exportingNotes=false;
        if(!sameOwner) {noteState=null;resumeNotes=false;}
        reopenNotes();
    }

    private void reopenNotes() {
        if(resumeNotes && !exportingNotes && ready && reading && !isFinishing() && !isDestroyed())
            showMarks();
    }

    private void hideNotes(boolean restore) {
        notesRequest++;
        if(noteList!=null) {
            noteState=restore?noteList.state():null;
            noteList.dismiss();
            noteList=null;
        }
        resumeNotes=restore;
    }

    private boolean changeNote(ReaderNotes.Item item,String value) {
        if(!ready || noteList==null) return false;
        try {
            if(value==null) Marks.remove(this,book.id,item.entry());
            else Marks.edit(this,book.id,item.entry(),value);
            var marks=Marks.list(this,book.id);
            localMarks(marks);
            noteList.replace(ReaderNotes.items(book,titles,marks));
            return true;
        } catch(JSONException failure) {
            message("批注已变动或内容过长，请重新检查");
            return false;
        }
    }

    private void showMarks() {
        if(!ready || !reading || exportingNotes || noteList!=null) return;
        int request=++notesRequest,opening=generation;
        var edition=book;
        var catalog=titles;
        resumeNotes=true;
        io.execute(()->{
            try {
                var items=ReaderNotes.items(edition,catalog,Marks.list(this,edition.id));
                runOnUiThread(()->{
                    if(notesRequest!=request || !reading || isFinishing() || isDestroyed()) return;
                    if(opening!=generation || !ready || edition!=book) {hideNotes(false);return;}
                    noteList=new ReaderNotesPanel(this,new ReaderNotesPanel.Actions() {
                        @Override public void close() {hideNotes(false);}
                        @Override public void jump(ReaderNotes.Item item) {
                            if(!ready || item.chapter()<0) return;
                            hideNotes(false);
                            load(item.chapter(),0,item.entry(),"",true);
                        }
                        @Override public boolean edit(ReaderNotes.Item item,String value) {
                            return changeNote(item,value);
                        }
                        @Override public boolean create(ReaderNotesPanel.Selection range,String value) {
                            if(!ready || !range.valid(page)) {
                                message("正文已变化，请重新选择原文");
                                return false;
                            }
                            return saveMark(range.from(),range.to(),value);
                        }
                        @Override public boolean delete(ReaderNotes.Item item) {
                            return changeNote(item,null);
                        }
                        @Override public void export(List<ReaderNotes.Item> matches,boolean markdown,String kind) {
                            if(ExportPanel.notes(BookActivity.this,book,matches,markdown,kind)) {
                                exportingNotes=true;
                                hideNotes(true);
                            } else message("暂时无法导出，请重试");
                        }
                    });
                    noteList.show(items,noteState);
                    noteState=null;
                });
            } catch(JSONException invalid) {
                runOnUiThread(()->{
                    if(notesRequest==request) {hideNotes(false);message("批注读取失败");}
                });
            }
        });
    }

    // OnPreDraw starts the clock only after the requested page is laid out.
    // Dialogs take window focus without necessarily pausing the activity.
    private void trackReading() {
        if(scroll==null) return;
        scroll.removeCallbacks(sampleTime);
        boolean foreground=reading && focused && !isFinishing() && !isDestroyed();
        if(clock.sample(foreground,ready,SystemClock.elapsedRealtime(),System.currentTimeMillis(),ZoneId.systemDefault()))
            scroll.postDelayed(sampleTime,1000);
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        focused=hasFocus;
        trackReading();
    }

    @Override protected void onResume() {
        super.onResume();
        if(book!=null) Marks.store(this).registerOnSharedPreferenceChangeListener(marksChanged);
        if(recovery!=null) recovery.pause(false);
        if(book!=null && !reading) {
            Sync.reading(this,book.id,true);
            held=false;
            reading=true;
            if(ready) {
                updateFooter();
                if(book.online!=null) book.online.displayed(this,chapter);
                displayMarks(readMarks());
                if(draft!=null) showFind(null);
                else reopenNotes();
                if(spread==null && !rendering.full) themes.resume();
                reopenWord();
            }
        }
        trackReading();
    }

    private void savePosition() {
        if(spread!=null && !extra() && jumped) {
            // On a resize or an in-flight turn, only commit the last displayed page.
            int pct=(int)(100L*chapter/book.linearCount);
            books.resume(book,chapter,0,completed?100:Math.min(99,Math.max(1,pct)),-1);
            Sync.saved(this,book,chapter,0,completed);
            jumped=false;
        } else if(spread==null && ready && !extra() && prose.getLayout()!=null && (jumped || scroll.getScrollY()!=restoredY)) {
            Layout layout=prose.getLayout();
            int y=scroll.getScrollY()-prose.getTop();
            int offset=readingOffset();
            int length=Math.max(1,page.body.length());
            int seen=rendering.slice.rawEnd(scroll.paginated()?scroll.end():layout.getLineEnd(layout.getLineForVertical(y+scroll.textHeight())));
            int progress=section.points.length>1?offset:seen;
            int pct=(int)(100*(chapter+progress/(double)length)/book.linearCount);
            books.resume(book,chapter,offset,completed?100:Math.min(99,Math.max(1,pct)),-1);
            Sync.saved(this,book,chapter,offset,completed);
            restoredY=scroll.getScrollY();
            restoredOffset=offset;
            jumped=false;
        }
    }

    @Override protected void onPause() {
        volumeKeys=0;
        pageIndex.pause();
        if(lookup!=null) { lookup.close();lookup=null; }
        themes.pause();
        if(book!=null) Marks.store(this).unregisterOnSharedPreferenceChangeListener(marksChanged);
        marksVersion++;
        if(resumeNotes) hideNotes(true);
        if(panel!=null) {
            draft=panel.input();
            resumeScan=find.running;
            panel.dismiss();
            panel=null;
        }
        if(find!=null) find.stop();
        if(recovery!=null) recovery.pause(true);
        if(directory!=null) directory.dismiss();
        if(downloads!=null) { downloads.dismiss(); downloads=null; }
        savePosition();
        if(reading) {
            reading=false;
            trackReading();
            // While the reader is in the background the screen still owns
            // this position. Upload edits, but do not adopt a peer's revision
            // as the base of a page that has never shown that revision.
            held=book.online!=null && page!=null && !isFinishing();
            if(held) Sync.request(this);
            else Sync.reading(this,book.id,false);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        pageIndex.close();
        themes.close();
        if(device!=null) device.close();
        generation++;
        hideNotes(false);
        if(scroll!=null) {
            scroll.removeCallbacks(resizePage);
            scroll.removeCallbacks(sampleTime);
        }
        if(updating!=null) updating.close();
        if(held) Sync.release(book.id);
        if(recovery!=null) recovery.clear();
        io.shutdownNow();
        if(images!=null) images.close();
        super.onDestroy();
    }
}
