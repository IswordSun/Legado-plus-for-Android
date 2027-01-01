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
import android.text.style.CharacterStyle;
import android.text.TextPaint;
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
    private ReaderOpening opening;
    private ReaderMenu menu;
    private ReaderReviews reviews;
    private OnlineFont chapterFont;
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
    private String[] sectionHeaders;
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
    private final Runnable checkpoint=this::checkpointPosition;
    private boolean checkpointPending;
    private PageSpread spread;
    private boolean singlePage;
    private SheetPanel sheetPanel;
    private int generation;
    private long pageReadyAt;
    private final Runnable resizePage=()->{
        if(ready && spread!=null && (spread.width!=scroll.getWidth() || spread.height!=scroll.getHeight()))
            // A search toolbar resize must not commit the preview as a page turn.
            load(chapter,0,null,"",false,singlePage,true);
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        books=new Books(this);
        prefs=getSharedPreferences("home",MODE_PRIVATE);
        String id=getIntent().getStringExtra("book");
        book=id==null?null:books.local(id);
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
        android.widget.FrameLayout stage=new android.widget.FrameLayout(this);
        add(root,stage,FULL,0,1);
        scroll=new ReaderViewport(this,new ReaderViewport.Actions() {
            public boolean selecting() { return ready && (BookActivity.this.selecting || prose.hasSelection()); }
            public boolean dismissColumnSelection() { return selection.dismissColumn(); }
            public void turn(boolean forward) { turnPage(forward); }
            public void edge(boolean forward) {
                if(ready && reading && focused && activeStop>=0 && !menu.visible() &&
                        !selecting() && !previewingHit()) crossBoundary(forward,true);
            }
            public void scrolled() { scheduleCheckpoint(); }
            public void tap(float x,float y) { tapPage(x,y); }
        });
        stage.addView(scroll,new android.widget.FrameLayout.LayoutParams(FULL,FULL,Gravity.CENTER));
        menu=new ReaderMenu(this,stage,scroll,book);
        device=new ReaderDevicePanel(this,root);
        if(menu.reviews!=null) {
            scroll.badges=new ParagraphBadges(this,scroll);
            reviews=new ReaderReviews(this,book.online,menu.reviews,io,scroll.badges);
            action(menu.reviews,"评论",()->{
                if(!ready || !reading || page==null || extra()) return;
                menu.show(false);
                reviews.open(book.online,page,titles.get(chapter),null,chapterFont);
            });
        }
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
        action(notes,"书签与笔记",()->{menu.show(false);showMarks();});
        download=menu.download;
        action(download,null,this::keepBook);
        restore=menu.restore;
        if(restore!=null) action(restore,"重新检查插图和脚注",this::restoreVisual);
        else showDownloadState();
        tocButton=menu.toc;
        action(tocButton,"目录",()->showContents(ReaderContents.ALL));
        findButton=menu.find;
        if(menu.pages!=null) action(menu.pages,"页面",this::chooseLayout);
        action(findButton,"全书查找",()->showFind(null));
        action(menu.zoom,"放大",()->{
            if(!ready || scroll.zoom==null) return;
            menu.show(false);
            scroll.zoom.toggle();
        });
        typography=menu.typography;
        action(typography,"阅读排版",()->{
            if(ready && reading && spread==null && !rendering.full) {
                menu.show(false);
                themes.open();
            }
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
                updateFooter();
                updateBookmark();
            }
        });
        contents=column();
        style=ReadingStyle.load(this);
        title=label("",24,GREEN,true);
        contents.addView(title);
        titleGap=new android.widget.Space(this);
        contents.addView(titleGap,1,dp(ReadingStyle.HEADING_GAP));
        prose=label("",style.size(),INK,false);
        prose.setTextIsSelectable(true);
        // Vertical cells and web glyphs need the builder's interval tree on long pages.
        prose.setSpannableFactory(new android.text.Spannable.Factory() {
            @Override public android.text.Spannable newSpannable(CharSequence source) {
                return scroll.vertical || (chapterFont!=null && chapterFont.restyled())?
                        new android.text.SpannableStringBuilder(source):super.newSpannable(source);
            }
        });
        // Returning from an IME or dialog can focus this entire selectable
        // view. Keep the paper visible under the actual selection and spans.
        prose.setDefaultFocusHighlightEnabled(false);
        prose.setTextClassifier(android.view.textclassifier.TextClassifier.NO_OP);
        prose.setCustomSelectionActionModeCallback(selection);
        selectionColor=prose.getHighlightColor();
        images=new ReaderImages(prose);
        images.watch(scroll);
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
            for(int i=0;i<32;i++) {
                int[] entry=state.getIntArray("link"+i);
                if(entry==null) break;
                history.addLast(entry);
            }
        }
        // Only a retained in-memory search can restore its preview. After process
        // death there is no return bar, so reopen the last committed position.
        boolean restorePage=sameCatalog && (!state.getBoolean("searchPreview") || previewingHit());
        if(restorePage) completed=state.getBoolean("completed",completed);
        // An interrupted opening has no displayed chapter to restore. Wait for
        // the login result instead of requesting the last saved chapter first.
        if(loginAction() instanceof ReadingRetry retry) {
            if(!retry.matches(this)) {
                message("书籍或目录已变化，请重新打开");
                finish();
                return;
            }
            if(retry.opening) {
                preview=state.getBoolean("preview");
                return;
            }
        }
        if(state==null) {
            long start=getIntent().getLongExtra("openingTime",SystemClock.uptimeMillis());
            opening=new ReaderOpening(this,book,start,false);
            stage.addView(opening,FULL,FULL);
            int selected=getIntent().getIntExtra("startChapter",-1);
            if(selected>=0 && selected!=book.chapter) opening.resume(selected,0);
            else opening.resume(book.chapter,prefs.getInt("offset:"+id,0));
            opening.enter(stage);
        }
        scroll.post(()->{
            if(!isDestroyed() && !isFinishing()) {
                int index=restorePage?state.getInt("chapter",book.chapter):book.chapter;
                int offset=prefs.getInt("offset:"+id,0);
                if(restorePage) offset=state.getInt("offset",offset);
                if(book.online!=null) {
                    int selected=state==null?getIntent().getIntExtra("startChapter",-1):-1;
                    boolean resume=!restorePage || !state.containsKey("chapter");
                    if(resume && selected>=0 && selected<book.count && selected!=book.chapter) {
                        index=selected;
                        offset=0;
                    }
                    String failure=restorePage?state.getString("openingFailure"):null;
                    preview=restorePage && state.getBoolean("preview");
                    prepareOnline(index,offset,resume && selected<0,false,failure);
                } else if(index<0 || index>=book.count || index>=book.linearCount && bodyReturn==null) load(0,0,null);
                else if(restorePage && state.containsKey("crop")) returnTo(state.getIntArray("crop"));
                else if(restorePage && state.containsKey("endnote") && !history.isEmpty()) {
                    int[] origin=history.peek();
                    load(index,offset,null,"",false,singlePage,false,null,null,false,null,
                            new EndnoteVisit(origin[1],offset,state.getInt("endnote")));
                } else load(index,offset,null);
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if(book!=null && book.online!=null) state.putString("catalog",book.online.catalog);
        if(page!=null) {
            state.putBoolean("searchPreview",previewingHit());
            state.putInt("chapter",chapter);
            state.putInt("offset",ready && prose.getLayout()!=null?readingOffset():restoredOffset);
            if(noteVisit!=null && state.getInt("offset")==noteVisit.target)
                state.putInt("endnote",noteVisit.end);
            state.putIntArray("return",bodyReturn);
            state.putBoolean("completed",completed);
            if(ready && scroll.zoom!=null && scroll.zoom.zoomed()) state.putIntArray("crop",location());
            int i=0;
            for(int[] ref:history) state.putIntArray("link"+i++,ref);
        }
        if(page==null && openingFailure!=null) state.putString("openingFailure",openingFailure);
        state.putBoolean("preview",preview);
        if(clock!=null) state.putInt("readingMillis",clock.remainder());
        super.onSaveInstanceState(state);
    }

    void resumeRefresh(String address,java.util.function.Consumer<Books.Book> action) {
        afterPageReady(()->{
            if(page!=null && page.chapter.equals(address)) action.accept(book);
            else message("当前章节已变化，请重新刷新");
        });
    }

    void refreshCatalog() {
        refreshCatalog(null);
    }
    void refreshCatalog(SerialUpdates.Resume retry) {
        if(!ready || book.online==null || page==null) return;
        clearFind();
        savePosition();
        String address=page.chapter;
        int request=++generation;
        java.util.function.Consumer<Books.Book> onRead=updated->{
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
            if(reading) showContents(ReaderContents.ALL);
        };
        updating=retry==null?new SerialUpdates(this,io,java.util.Collections.singletonList(book),address,onRead)
                :retry.start(this,io,onRead);
    }

    private void showContents(int filter) {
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
        directory.show(filter,()->directory=null);
    }

    // Load the table independently. A failed body must not take the table
    // down with it, and choosing a saved chapter never needs another DAV call.
    private void prepareOnline(int index,int offset,boolean resume,boolean repair,String failure) {
        prepareOnline(index,offset,resume,repair,failure,null);
    }

    private void prepareOnline(int index,int offset,boolean resume,boolean repair,String failure,Runnable afterCatalog) {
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
                    if(remote!=null && opening!=null) opening.remotePosition();
                    if(afterCatalog!=null) afterCatalog.run();
                    else if(failure!=null) {
                        showFailure(openingIndex,failure,r->r.load(r.openingIndex,r.openingOffset,null),null);
                    } else load(openingIndex,openingOffset,null);
                });
            } catch(IOException | RuntimeException e) {
                String reason=!repair?"请点重试，重新获取这本书的原目录。":
                        e instanceof Online.Problem?e.getMessage():"未能恢复目录，请检查网络后重试";
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    showFailure(index,reason,r->r.prepareOnline(index,offset,resume,true,null),
                            e instanceof SourceSessions.LoginRequired login?login:null);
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

    // Retry implementations carry only immutable arguments, never the old reader.
    private interface Retry { void run(BookActivity reader); }
    private record ReadingRetry(String id,String catalog,int index,String reason,Retry retry,
                                boolean opening,boolean repair,boolean remote) implements Page.LoginAction {
        boolean matches(BookActivity r) {
            return r.book!=null && r.book.online!=null && id.equals(r.book.id) &&
                    catalog.equals(r.book.online.catalog);
        }
        public void resume(Page host,SourceSessions.LoginRequired login,boolean ok) {
            if(!(host instanceof BookActivity r) || !matches(r)) return;
            Runnable next=()->{
                if(ok) r.retryChapter(login,retry);
                else r.showFailure(index,reason,retry,login);
            };
            if(!opening) r.afterPageReady(next);
            else if(repair) next.run();
            else r.prepareOnline(index,0,remote,false,null,next);
        }
    }
    private void retryChapter(SourceSessions.LoginRequired login,Retry retry) {
        Books.Book latest=books.local(book.id);
        if(latest==null || latest.online==null || !latest.online.catalog.equals(book.online.catalog)
                || !login.url.equals(latest.online.sourceUrl) || !login.current(this)) {
            message("书籍、目录或账号已变化，请重新打开");
            finish();
            return;
        }
        retry.run(this);
    }
    private Runnable afterRestore;
    private void afterPageReady(Runnable action) {
        if(ready) action.run();
        else afterRestore=action;
    }
    void restoreDownloads(String selected,boolean fromContents) {
        if(book!=null && book.online!=null && book.id.equals(selected))
            afterPageReady(fromContents?()->showContents(ReaderContents.NEW):this::keepBook);
    }

    private void finishOpening() {
        if(opening!=null) { opening.close(); opening=null; }
    }
    private void showFailure(int index,String reason,Retry retry,SourceSessions.LoginRequired login) {
        finishOpening();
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
                }:()->{
                    if(login==null) retry.run(this);
                    else retryChapter(login,retry);
                },catalog?null:()->showContents(ReaderContents.SAVED),login,
                login==null?null:new ReadingRetry(book.id,book.online.catalog,index,reason,retry,
                        page==null,catalog,pending!=null));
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
        if(reading && scroll.insidePage(y) && y>=scroll.getPaddingTop() &&
                y<scroll.getHeight()-scroll.getPaddingBottom() && pickMark(x-prose.getLeft(),localY)) return;
        if(reviews!=null && reading && !extra()) {
            JSONObject mark=scroll.badges.hit(x,y);
            if(mark!=null) {
                reviews.open(book.online,page,titles.get(chapter),mark,chapterFont);
                return;
            }
        }
        float fraction=scroll.vertical?1-y/Math.max(1,scroll.getHeight()):x/Math.max(1,scroll.getWidth());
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
        int side=style.inset(this,scroll.screenWidth());
        scroll.paginate(title,prose,rendering.full?0:scroll.vertical?side:margin(true,h),
                rendering.full?0:scroll.vertical?side:margin(false,h),local,last);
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
            pageMoved();
            scheduleCheckpoint();
            return;
        }
        crossBoundary(forward,false);
    }

    private void crossBoundary(boolean forward,boolean scrolling) {
        if(forward) {
            if(rendering.slice.next>=0) load(chapter,rendering.slice.next,null);
            else if(extra()) returnToBody();
            else if(rendering.sectionEnd>=0) load(chapter,rendering.sectionEnd,null);
            else if(chapter+1<book.linearCount) load(chapter+1,0,null);
            else if(scrolling) message("已经是最后一章");
            else ReaderDisplay.show(new AlertDialog.Builder(this).setTitle("已经是最后一页")
                    .setPositiveButton("标为读完",(d,i)->{ completed=true; jumped=true; finish(); })
                    .setNegativeButton("继续阅读",null).create());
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
        String label=extra()?"附页":section.progress(slot);
        if(scroll.paginated() && !rendering.full && (extra() || !device.whole()) && reading) {
            label+=(label.isEmpty()?"":"  ·  ")+pageIndex.local(this,books,book,titles,navigation,images,style,device.simplified(),
                    scroll,chapter,rendering,page,data,stops,section,slot,this::updateFooter);
        }
        displayProgress(label);
    }

    private void displayProgress(String label) {
        boolean canSwitch=!rendering.viewportImage && !extra() && (spread!=null || scroll.paginated());
        menu.progress.setClickable(canSwitch);
        if(canSwitch && device.whole() && reading) {
            label=pageIndex.show(this,books,book,titles,navigation,images,style,device.simplified(),
                    scroll,chapter,rendering,spread,page,data,section,this::updateFooter);
        } else if(!scroll.paginated() || rendering.full) pageIndex.pause();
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
            action(count,count.getText()+(book.sheets()?"，跳转页码":"，切换单页或自动跨页"),this::chooseLayout);
            return;
        }
        int slot=section.slot(readingOffset());
        updateProgress(slot);
        if(slot==activeStop) return;
        activeStop=slot;
        if(sectionHeaders!=null) menu.chapter.setText(sectionHeaders[slot]);
        boolean more=earlierSlice() || !extra() && (slot>0 || chapter>0);
        previous.setEnabled(more);
        previous.setAlpha(more?1:.35f);
        previous.setText(earlierSlice() || extra()?"上一段":"上一章");
        next.setText(laterSlice()?"下一段":extra()?"返回正文":
                section.next(slot)>=0 || chapter+1<book.linearCount?"下一章":"读完");
        count.setText(extra()?"附页":section.progress(slot));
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
        else returnTo(bodyReturn);
    }

    private int[] location() {
        return scroll.zoom==null?new int[]{chapter,readingOffset()}:scroll.zoom.location(chapter,0);
    }

    private void returnTo(int[] point) {
        load(point[0],point[1],null,"",false,singlePage,false,null,null,false,point,null);
    }

    private void chooseLayout() {
        if(!ready || spread==null) return;
        PageSpread frame=spread;
        if(book.sheets()) {
            menu.show(false);
            if(sheetPanel==null) sheetPanel=new SheetPanel(this,prefs);
            sheetPanel.show(book,chapter,target->{
                if(ready && spread==frame) setLayout(target,false);
            });
        } else if(frame.paired()) {
            ReaderDisplay.show(new AlertDialog.Builder(this).setTitle("切换为单页阅读")
                .setItems(new String[]{"左页 · 第 "+(frame.left+1)+" 页","右页 · 第 "+(frame.right+1)+" 页"},
                    (d,i)->{if(spread==frame) setLayout(i==0?frame.left:frame.right,true);})
                .setNegativeButton("保留跨页",null).create());
        } else {
            ReaderDisplay.show(new AlertDialog.Builder(this).setTitle("页面显示")
                .setSingleChoiceItems(new String[]{"自动跨页","单页阅读"},singlePage?1:0,(d,i)->{
                    d.dismiss();
                    if(spread==frame && (i==1)!=singlePage) setLayout(chapter,i==1);
                }).setNegativeButton("取消",null).create());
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

    private void zoomChanged() {
        PageZoom zoom=scroll.zoom;
        menu.zoomed(zoom.zoomed());
        scroll.invalidate();
        if(zoom.zoomed() && !zoom.requested) {
            zoom.requested=true;
            images.detail(books,book,chapter,spread,singlePage,zoom);
        }
    }

    private void fixedGestures() {
        GestureDetector detector=new GestureDetector(this,new GestureDetector.SimpleOnGestureListener() {
            private boolean current(MotionEvent e) {
                return e!=null && ready && spread!=null && !isFinishing() && !isDestroyed()
                        && e.getDownTime()>=pageReadyAt;
            }
            @Override public boolean onDown(MotionEvent e) {return true;}
            @Override public boolean onScroll(MotionEvent start,MotionEvent end,float dx,float dy) {
                if(!current(start) || !scroll.zoom.zoomed() || menu.visible()) return false;
                scroll.zoom.drag(-dx,-dy);
                return true;
            }
            @Override public boolean onDoubleTapEvent(MotionEvent e) {
                if(current(e) && e.getActionMasked()==MotionEvent.ACTION_UP) {
                    if(scroll.zoom.zoomed() || book.sheets()) scroll.zoom.toggle();
                    else setLayout(spread.pageAt(e.getX()),!singlePage);
                }
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if(!current(e)) return false;
                if(menu.visible()) {menu.show(false);return true;}
                float x=scroll.zoom.pageX(e.getX()),y=scroll.zoom.pageY(e.getY());
                JSONObject target=spread.hit(x,y);
                if(target!=null) {
                    int physical=target.optInt("spine",-1);
                    if(physical>=0) {
                        focusPage(spread.pageAt(x));
                        link(physical,target.optString("fragment",""));
                    }
                } else if(scroll.zoom.canTurn() && (e.getX()<spread.width*.24 || e.getX()>spread.width*.76)) {
                    swipe((e.getX()>spread.width/2f)!=spread.rtl);
                } else menu.show(true);
                return true;
            }
            @Override public boolean onFling(MotionEvent start,MotionEvent end,float vx,float vy) {
                if(!current(start) || !scroll.zoom.canTurn()) return false;
                float dx=end.getX()-start.getX(),dy=end.getY()-start.getY();
                if(Math.abs(dx)>Math.max(dp(32),Math.abs(dy)*1.25f)) swipe((dx<0)!=spread.rtl);
                return true;
            }
        });
        detector.setIsLongpressEnabled(false);
        prose.setOnTouchListener((v,e)->{
            if(ready && scroll.zoom!=null && e.getDownTime()>=pageReadyAt) scroll.zoom.touch(e,detector);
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

    void keepBook() {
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
        ReaderDisplay.show(new AlertDialog.Builder(this).setTitle("注释").setView(box).setPositiveButton("关闭",null).create());
    }

    // All three offsets refer to the original chapter, before slicing or display conversion.
    private record EndnoteVisit(int source,int target,int end) {}
    private EndnoteVisit noteVisit;

    @Override public void endnote(int source,int offset,int end) {
        if(!ready || isFinishing() || page==null || source<0 || offset<=source ||
                end<=offset || end>page.body.length()) return;
        load(chapter,offset,null,"",true,singlePage,false,null,null,false,null,new EndnoteVisit(source,offset,end));
    }

    @Override public void link(int spine,String fragment) {
        if(ready && !isFinishing()) load(book.logical(spine),0,null,fragment,true);
    }

    @Override public void onBackPressed() {
        if(selection.dismissColumn()) return;
        if(menu.visible()) menu.show(false);
        else if(ready && find!=null && find.origin!=null) showFind(null);
        else if(ready && extra()) returnToBody();
        else if(ready && !history.isEmpty()) {
            returnTo(history.pop());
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
        action(leave,"结束查找",()->{
            if(!ready || !previewingHit()) return;
            // Rotation may have rebuilt this page without a jump. Confirm it
            // before removing the search bar triggers a new pagination pass.
            find.origin=null;
            jumped=true;
            savePosition();
            clearFind();
            updateReviewPage();
        });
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
    private ReaderFind.Section currentSection() {
        return ReaderFind.Section.at(chapter,page,stops,section,readingOffset());
    }
    private void startFind(String text,boolean chapterOnly) {
        if(book.pdf() && scroll.zoom!=null) scroll.zoom.clearHit();
        ReaderFind.Section scope=chapterOnly?currentSection():null;
        if(text.isEmpty()) {
            find.reset(scope);
            refreshFind();
        } else find.start(text,scope,page,data,this::refreshFind);
        if(find.origin!=null) {updateFindBar();displayMarks(readMarks());}
    }
    private void showFind(String query) {
        if(!ready || extra() || panel!=null || !reading || isFinishing() || isDestroyed()) return;
        menu.show(false);
        if(find==null || !find.belongs(this,book)) find=new ReaderFind(this,book,titles,stops);
        boolean hasText=spread==null && !page.body.isEmpty();
        if(find.section!=null) find.relocate(hasText?currentSection():null);
        panel=new ReaderFindPanel(this,find,titles,find.selected,hasText,new ReaderFindPanel.Actions() {
            @Override public void start(String text,boolean chapterOnly) {startFind(text,chapterOnly);}
            @Override public void resume() {find.resume(page,data,BookActivity.this::refreshFind);}
            @Override public void stop() {find.stop();refreshFind();}
            @Override public void choose(int i) {chooseHit(i);}
            @Override public void close() {panel=null;find.stop();}
        });
        panel.show();
        if(query!=null) {
            panel.input(query);
            startFind(query,false);
        } else {
            if(draft!=null) panel.input(draft);
            if(find.pausedForHit || resumeScan) find.resume(page,data,this::refreshFind);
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
        if(find.origin==null) savePosition();
        var origin=find.origin==null?
                new ReaderFind.Origin(chapter,readingOffset(),page.document,completed):find.origin;
        load(hit.chapter(),book.pdf()?0:hit.start(),null,"",false,singlePage,false,new FindJump(find,i,hit,origin));
    }

    private boolean previewingHit() { return find!=null && find.origin!=null; }

    private void clearFind() {
        if(find==null) return;
        if(book.pdf() && scroll.zoom!=null) scroll.zoom.clearHit();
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
            updateReviewPage();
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
            find=new ReaderFind(this,book,titles,stops);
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

    boolean usesWebSourceHan() {
        return chapterFont!=null && chapterFont.sourceHan && style.font()!=ReadingStyle.SOURCE_HAN;
    }

    CharSequence displayExcerpt(Marks.Entry saved,String excerpt) {
        if(chapterFont==null || page==null || saved!=null && (!saved.chapter.equals(page.chapter) ||
                !saved.matchesDocument(page.document))) return excerpt;
        return chapterFont.display(excerpt);
    }

    void refreshColumnGlyphs() {
        if(ready && rendering!=null && rendering.vertical && prose.getText() instanceof android.text.Spannable text)
            VerticalText.refreshSupplement(text);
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
        load(index,position,target,fragment,follow,single,refresh,jump,changed,tail,null,null);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single,
                      boolean refresh,FindJump jump,ReadingStyle changed,boolean tail,int[] returningTo,EndnoteVisit visit) {
        if(index<0 || titles!=null && index>=titles.size()) {message("章节不存在");return;}
        if(checkpointPending) checkpointPosition();
        int request=++generation;
        if(recovery!=null) waiting();
        CloudShelf.OnlinePosition remote=page==null && pending!=null && pending.chapter==index?pending:null;
        Retry retry=r->r.load(index,position,target,fragment,follow,single,refresh,null,changed,tail);
        scroll.removeCallbacks(resizePage);
        boolean fixed=book.fixed(index);
        // A PDF hit is a temporary overlay. Its UTF-16 range must never be
        // interpreted as a reading position inside the fixed-page placeholder.
        ReaderFind.Hit pdfHit=book.pdf()?(jump!=null?jump.hit:
                (page==null || refresh) && previewingHit() && find.selected>=0?
                        find.hits.get(find.selected):null):null;
        boolean reflow=changed!=null;
        boolean simplify=device.simplified(),paging=device.pages();
        ReadingStyle layoutStyle=reflow?changed:style;
        boolean reuse=jump==null && !fixed && (!refresh || reflow) && page!=null && chapter==index;
        boolean openingExtra=index>=book.linearCount;
        if(openingExtra && page!=null && !extra()) savePosition();
        int[] origin=page!=null && !extra() && (follow || openingExtra)?location():null;
        if(origin!=null && visit!=null) origin[1]=visit.source;
        int width=scroll.screenWidth(),height=scroll.screenHeight();
        int inset=layoutStyle.inset(this,width);
        float size=layoutStyle.em(this);
        android.text.TextPaint layoutPaint=!fixed && (android.os.Build.VERSION.SDK_INT<35 || book.online!=null)
                ?new android.text.TextPaint(prose.getPaint()):null;
        int breaks=prose.getBreakStrategy(),hyphens=prose.getHyphenationFrequency();
        var columns=pageIndex.columns(this,book,width,height,layoutStyle,simplify);
        menu.show(false);
        ready=false;
        if(reviews!=null && chapter!=index) reviews.pause();
        trackReading();
        count.setText("读取中");
        ReaderOpening first=opening;
        io.execute(()->{
            try {
                List<String> toc=titles==null?books.chapters(book):titles;
                JSONArray nav=titles==null && book.rich?books.navigation(book):navigation;
                int[] levels=titles==null && book.rich && (nav==null || nav.length()==0)?books.depths(book):depths;
                String name=toc.get(index);
                if(jump!=null) jump.scan.verify();
                JSONObject doc=jump!=null && book.online!=null?books.cachedPage(book,index):
                        reuse?data:fixed?books.page(book,index,width,height,single):
                        (book.rich || book.online!=null)?books.page(book,index):new JSONObject();
                if(doc==null) throw new IOException("没有缓存正文");
                PageSpread frame=fixed?new PageSpread(doc,index,book.count,book.linearCount,width,height):null;
                String raw=reuse?page.raw:(book.rich || book.online!=null)?doc.getString("text"):books.read(book,index);
                TxtPosition p=reuse?page:new TxtPosition(book.id,book.address(index),name,raw,book.rich,fixed);
                if(pdfHit!=null) {
                    JSONObject layer=books.pdfHit(book,pdfHit);
                    TxtPosition projection=new TxtPosition(book.id,index,name,layer.getString("text"),true);
                    if(pdfHit.chapter()!=index || !ReaderFind.valid(pdfHit,projection,layer))
                        throw new IOException("PDF 文字已变化");
                    frame.highlight(doc,layer.getJSONArray("rects"));
                } else if(jump!=null && (jump.hit!=null?!ReaderFind.valid(jump.hit,p,doc):
                        !jump.origin.document().equals(p.document) || p.bytes(position)<0))
                    throw new IOException("正文已变化");
                ChapterStops outline=stops==null?new ChapterStops(book.linearCount,nav,book::logical):stops;
                ChapterStops.Section part=reuse?section:outline.resolve(index,p,doc);
                if(!reuse) readerNotes.remember(index,p,part);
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
                OnlineFont font=book.online==null?null:OnlineFont.prepare(this,doc,layoutStyle);
                if(first!=null && !fixed) {
                    boolean known=!outline.shared(index) || outline.complete(index,part);
                    var previewPage=new ProgressPreview.Page(p,part,known,ReaderSlice.exclusions(p,doc));
                    CharSequence text=first.convert(previewPage.opening(at),font);
                    runOnUiThread(()->{
                        if(opening==first && request==generation && !isDestroyed() && !isFinishing())
                            first.showText(text);
                    });
                }
                OnlineArt.Image[] paths=book.online==null?new OnlineArt.Image[0]:OnlineArt.resolve(this,book.online,doc,false);
                RichPage view=columns!=null && RichPage.vertical(p,doc,at) && !fixed?
                        columns.page(p,doc,at,name,images,this,part,paths,true):
                        new RichPage(p,doc,at,name,width,height,inset,size,images,this,part,paths,layoutStyle);
                boolean convert=simplify && !view.full;
                String displayTitle=convert?Lexicon.readerText(this,view.heading):view.heading;
                String headerTitle=convert?Lexicon.readerText(this,name):name;
                // Prepare captions on the loader thread. Reflow or scrolling can
                // move the viewport into a different TOC entry in the same file.
                String[] headers=part.labels==null || fixed?null:new String[part.points.length];
                if(headers!=null) for(int i=0;i<headers.length;i++) {
                    String label=part.label(i,name);
                    headers[i]=convert?Lexicon.readerText(this,label):label;
                }
                CharSequence displayed=view.displayedText(this,simplify);
                if(font!=null) displayed=font.display(displayed);
                boolean justify=!fixed && !view.full && !view.vertical;
                if(justify && layoutPaint!=null) {
                    layoutPaint.setTypeface(layoutStyle.face(this));
                    layoutPaint.setTextSize(size);
                    if(android.os.Build.VERSION.SDK_INT<35)
                        displayed=ProseAlignment.legacy(displayed,layoutPaint,width-2*inset);
                    else if(font!=null && font.restyled())
                        ProseAlignment.spaceWebGlyphs((Spanned)displayed,layoutPaint,width-2*inset,breaks,hyphens);
                }
                CharSequence display=displayed;
                List<Marks.Entry> saved=readMarks();
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    if(fixed && (width!=scroll.screenWidth() || height!=scroll.screenHeight())) {
                        load(index,position,target,fragment,follow,single,refresh,jump,changed,tail);
                        return;
                    }
                    if(!refresh || chapter!=index) noteVisit=visit;
                    if(noteVisit!=null && (noteVisit.target!=at || noteVisit.end>p.body.length())) noteVisit=null;
                    if(openingExtra && origin!=null) bodyReturn=origin;
                    else if(origin!=null) {
                        if(history.size()==32) history.removeLast();
                        history.push(origin);
                    }
                    if(!openingExtra) {
                        boolean returning=bodyReturn!=null && bodyReturn[0]==index && bodyReturn[1]==at;
                        if(!refresh && page!=null && !returning && (!fixed || index!=chapter)) {
                            jumped=true;
                            if(noteVisit==null) completed=false;
                        }
                        bodyReturn=null;
                    }
                    if(jump!=null) {
                        if(jump.hit==null) {
                            completed=jump.origin.completed();
                            jumped=false;
                            find.origin=null;
                        } else find.origin=jump.origin;
                        find.selected=jump.index;
                        if(jump.hit!=null) find.viewport=null;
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
                    scroll.zoom=fixed?new PageZoom(this,frame,this::zoomChanged):null;
                    menu.zoom.setVisibility(fixed?View.VISIBLE:View.GONE);
                    menu.zoomed(false);
                    page=p;
                    data=doc;
                    chapterFont=font;
                    stops=outline;
                    section=part;
                    sectionHeaders=headers;
                    if(!reflow) images.cancelDownload();
                    if(restore!=null) {
                        restore.setEnabled(true);
                        restore.setText("补图");
                        restore.setVisibility(doc.optBoolean("canRefresh")?View.VISIBLE:View.GONE);
                    }
                    selection.dismissColumn();
                    rendering=view;
                    displayContent=display;
                    glyphPressAt=0;
                    if(view.vertical && !fixed) prose.setOnLongClickListener(v->selection.beginColumn());
                    else if(scroll.vertical) {
                        prose.setOnLongClickListener(null);
                        prose.setLongClickable(!fixed);
                    }
                    scroll.vertical=view.vertical;
                    if(!fixed) prose.setOnTouchListener(view.vertical || font!=null?this::trackGlyphPress:null);
                    scroll.configure(paging || view.full || view.vertical,fixed);
                    menu.content(headers==null?headerTitle:headers[part.slot(at)],view.full || fixed,simplify,view.viewportImage);
                    menu.navigation.setVisibility(fixed || openingExtra || !paging && !view.full?View.VISIBLE:View.GONE);
                    titles=toc;
                    depths=levels;
                    navigation=nav;
                    chapter=index;
                    if(scroll.badges!=null) scroll.badges.bind(p,
                            fixed || view.full || extra()?null:view.slice,prose);
                    findButton.setVisibility(extra() || book.sheets() && !book.pdf()?View.GONE:View.VISIBLE);
                    updateFindBar();
                    title.setText(displayTitle);
                    title.setVisibility(view.heading.isEmpty()?View.GONE:View.VISIBLE);
                    titleGap.setVisibility(view.heading.isEmpty()?View.GONE:View.INVISIBLE);
                    style=layoutStyle;
                    ProseAlignment.apply(prose,justify);
                    typography.setVisibility(fixed || view.full?View.GONE:View.VISIBLE);
                    if(fixed || view.full) {
                        contents.setPadding(0,0,0,0);
                        prose.setTypeface(android.graphics.Typeface.DEFAULT);
                        prose.setTextSize(19);
                        prose.setLineSpacing(0,1);
                    } else {
                        // Reserve enough trailing space for an exact, top-aligned short final page.
                        if(view.vertical) contents.setPadding(margin(true,height),inset,margin(false,height),width);
                        else contents.setPadding(inset,margin(true,height)-scroll.getPaddingTop(),inset,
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
                            if(!fixed && (paging || view.full || view.vertical)) paginate(at,tail);
                            else {
                                int y=local==0?0:prose.getTop()+layout.getLineTop(line);
                                scroll.scrollTo(0,tail && !fixed?contents.getHeight():y);
                                restoredY=scroll.getScrollY();
                                restoredOffset=tail && !fixed?currentOffset():Math.min(at,page.body.length());
                            }
                            ready=true;
                            finishOpening();
                            updateReviewPage();
                            if(book.online!=null) pageIndex.retryMissing();
                            pageReadyAt=SystemClock.uptimeMillis();
                            if(scroll.zoom!=null) {
                                if(book.sheets() && prefs.getBoolean("fit:"+book.id,false))
                                    scroll.zoom.fitWidth(frame.fitScale);
                                scroll.zoom.restore(returningTo);
                            }
                            trackReading();
                            activeStop=-1;
                            updateFooter();
                            updateBookmark();
                            refreshPendingMarks();
                            if(book.online==null && jumped && reading && !refresh && jump==null && !previewingHit()) {
                                // A local chapter/window turn can finish before onPause.
                                // Keep the displayed anchor if Android stops the process.
                                savePosition();
                            }
                            if(book.online!=null) {
                                // A force-stop skips onPause. Checkpoint only a successful,
                                // visible jump; inspecting or downloading never counts as reading.
                                pending=null;
                                if(remote!=null && remote.display(BookActivity.this,books,book,located,trail))
                                    completed=located[2]==100;
                                if(reading) book.online.displayed(BookActivity.this,chapter);
                                if(jumped && reading && !previewingHit()) savePosition();
                                if(reflow) loadPictures(view,false);
                                else if(jump==null && (find==null || find.origin==null && draft==null)) retryPictures(view);
                            }
                            if(draft!=null) showFind(null);
                            else reopenNotes();
                            if(reading && !fixed && !view.full) themes.resume();
                            reopenWord();
                            if(afterRestore!=null) {
                                Runnable next=afterRestore;
                                afterRestore=null;
                                scroll.post(()->{
                                    if(reading && request==generation && !isFinishing() && !isDestroyed()) next.run();
                                });
                            }
                            if(fixed && (width!=scroll.screenWidth() || height!=scroll.screenHeight())) scroll.post(resizePage);
                            return true;
                        }
                    });
                });
            } catch(IOException | JSONException | RuntimeException e) {
                if(jump!=null) {findFailed(request,jump);return;}
                loadFailed(request,index,retry,e instanceof Online.Problem || e instanceof Dav.Problem ? e.getMessage() :
                        book.online!=null?"章节读取失败，请检查网络或缓存":"章节读取失败，请检查本机副本",
                        e instanceof SourceSessions.LoginRequired login?login:null);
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
                updateFooter();
                updateBookmark();
                return true;
            }
        });
    }

    private void loadFailed(int request,int index,Retry retry,String reason) {
        loadFailed(request,index,retry,reason,null);
    }
    private void loadFailed(int request,int index,Retry retry,String reason,SourceSessions.LoginRequired login) {
        runOnUiThread(()->{
            if(request!=generation || isDestroyed() || isFinishing()) return;
            afterRestore=null;
            if(recovery!=null) showFailure(index,reason,retry,login);
            else message(reason);
            if(page==null) {
                if(recovery==null) finish();
                return;
            }
            if(restore!=null) {restore.setText("补图");restore.setEnabled(true);}
            ready=true;
            updateReviewPage();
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
        var outline=noteList!=null && noteList.listing()?stops:null;
        var edition=book;
        io.execute(()->{
            var latest=readMarks();
            readerNotes.prepare(books,edition,outline,latest);
            runOnUiThread(()->{
                if(!reading || version!=marksVersion || isFinishing() || isDestroyed()) return;
                if(!ready || selecting || generation!=opening) {
                    marksPending=true;
                    if(generation!=opening) refreshPendingMarks();
                    return;
                }
                displayMarks(latest);
                if(noteList!=null) noteList.refresh(readerNotes.items(book,titles,latest));
            });
        });
    }

    private void localMarks(List<Marks.Entry> marks) {
        marksVersion++;
        marksPending=false;
        displayMarks(marks);
    }

    private static class Ink extends CharacterStyle {
        final String revision;
        Ink(String revision) { this.revision=revision; }
        @Override public void updateDrawState(TextPaint paint) { paint.setUnderlineText(true); }
    }

    private float glyphX,glyphY;
    private long glyphPressAt;
    private int selectionColor;

    private boolean trackGlyphPress(View v,MotionEvent event) {
        if(event.getActionMasked()==MotionEvent.ACTION_DOWN && !selecting) {
            glyphPressAt=event.getEventTime();
            glyphX=event.getX()-prose.getTotalPaddingLeft()+prose.getScrollX();
            glyphY=event.getY()-prose.getTotalPaddingTop()+prose.getScrollY();
        } else if(event.getActionMasked()==MotionEvent.ACTION_CANCEL || event.getPointerCount()!=1 ||
                event.getActionMasked()==MotionEvent.ACTION_MOVE &&
                Math.max(Math.abs(glyphX-event.getX()+prose.getTotalPaddingLeft()-prose.getScrollX()),
                         Math.abs(glyphY-event.getY()+prose.getTotalPaddingTop()-prose.getScrollY()))>
                         android.view.ViewConfiguration.get(this).getScaledTouchSlop()) {
            glyphPressAt=0;
        }
        return false;
    }

    private void paintColumn(android.graphics.Canvas canvas,android.graphics.Paint paint,
            int top,int baseline,int bottom,CharSequence text,int start,int line,Object span,int fill) {
        Layout layout=prose.getLayout();
        if(layout==null || !(text instanceof Spanned marked) || line>=layout.getLineCount()) return;
        int a=Math.max(start,marked.getSpanStart(span));
        int b=Math.min(layout.getLineVisibleEnd(line),marked.getSpanEnd(span));
        if(b<=a) return;
        float from=VerticalText.boundary(layout,marked,line,a);
        float to=VerticalText.boundary(layout,marked,line,b);
        int original=paint.getColor();
        if(fill!=0) paint.setColor(fill);
        VerticalText.Band band=VerticalText.inkBand(layout,marked,a,b,top,baseline,bottom);
        int edge=Math.min(band.top()+dp(1),band.bottom());
        canvas.drawRect(Math.min(from,to),fill==0?band.top():edge,
                Math.max(from,to),fill==0?edge:band.bottom(),paint);
        paint.setColor(original);
    }

    private final class ColumnTint implements android.text.style.LineBackgroundSpan {
        final int color;
        ColumnTint(int color) {this.color=color;}
        @Override public void drawBackground(android.graphics.Canvas canvas,android.graphics.Paint paint,
                int left,int right,int top,int baseline,int bottom,CharSequence text,int start,int end,int line) {
            paintColumn(canvas,paint,top,baseline,bottom,text,start,line,this,color);
        }
    }

    private void annotate(android.text.Spannable text,int from,int to,Ink ink,int color) {
        if(ink!=null) text.setSpan(ink,from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if(color!=0) text.setSpan(rendering.vertical?new ColumnTint(color):new BackgroundColorSpan(color),
                from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if(chapterFont!=null && chapterFont.restyled() && !rendering.vertical)
            CompanionGlyphs.decorate(text,from,to,color,ink!=null);
    }

    // A vertical cell paints its own glyph, so a TextPaint underline does
    // not reliably reach it. Paint one rule per selected column instead.
    private final class VerticalInk extends Ink implements android.text.style.LineBackgroundSpan {
        VerticalInk(String revision) { super(revision); }
        @Override public void updateDrawState(TextPaint paint) {}
        @Override public void drawBackground(android.graphics.Canvas canvas,android.graphics.Paint paint,
                int left,int right,int top,int baseline,int bottom,CharSequence text,int start,int end,int line) {
            paintColumn(canvas,paint,top,baseline,bottom,text,start,line,this,0);
        }
    }

    // Hit only the visible part of the saved span, not a nearby link, the
    // margin or a soft wrap. Let Layout handle bidi text and first-line indents.
    private boolean pickMark(float x,float y) {
        Layout layout=prose.getLayout();
        if(layout==null || !(prose.getText() instanceof Spanned text)) return false;
        x-=prose.getTotalPaddingLeft();
        y-=prose.getTotalPaddingTop();
        if(y<0 || y>=layout.getHeight() || x<0 || x>=layout.getWidth()) return false;
        int line=layout.getLineForVertical((int)y);
        int first=layout.getLineStart(line),end=layout.getLineVisibleEnd(line);
        if(end<=first || x<layout.getLineLeft(line) || x>=layout.getLineRight(line)) return false;
        Ink[] hits=text.getSpans(first,end,Ink.class);
        for(int i=hits.length-1;i>=0;i--) {
            Ink ink=hits[i];
            int a=Math.max(first,text.getSpanStart(ink)),b=Math.min(end,text.getSpanEnd(ink));
            if(b<=a) continue;
            if(scroll.vertical) {
                float from=VerticalText.boundary(layout,text,line,a),to=VerticalText.boundary(layout,text,line,b);
                if(x<Math.min(from,to) || x>=Math.max(from,to)) continue;
            } else {
                android.graphics.Path path=new android.graphics.Path();
                layout.getSelectionPath(a,b,path);
                android.graphics.Region hit=new android.graphics.Region();
                hit.setPath(path,new android.graphics.Region((int)x,(int)y,(int)x+1,(int)y+1));
                if(hit.isEmpty()) continue;
            }
            noteState=ReaderNotesPanel.State.detail(ink.revision);
            showMarks();
            return true;
        }
        return false;
    }

    private void displayMarks(List<Marks.Entry> marks) {
        selection.dismissColumn();
        bookmarks.clear();
        anchors.clear();
        ReaderSlice slice=rendering.slice;
        android.text.Spannable text=chapterFont!=null && chapterFont.restyled()?
                new android.text.SpannableStringBuilder(displayContent):new SpannableString(displayContent);
        if(noteVisit!=null) {
            int from=slice.offset(noteVisit.target),to=slice.endOffset(noteVisit.end);
            if(to>from) annotate(text,from,to,null,Page.night?0xff365846:0xff8adbc4);
        }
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
                Ink ink=rendering.vertical?new VerticalInk(entry.revision):new Ink(entry.revision);
                annotate(text,from,to,ink,entry.note.isEmpty()?0:Page.night?0xff59422a:0xffffeac7);
            }
        }
        if(find!=null && find.selected>=0) {
            var hit=find.hits.get(find.selected);
            if(hit.chapter()==chapter && hit.document().equals(page.document) && slice.contains(hit.start())) {
                int from=slice.offset(hit.start()),to=slice.endOffset(hit.end());
                if(to>from) annotate(text,from,to,null,Page.night?0xff365846:0xff8adbc4);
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
        if(scroll.getScrollY()>0 && rendering.slice.next<0 && !scroll.canScrollVertically(1)) {
            // The next TOC entry may share the file but have its own view.
            int end=rendering.slice.rawEnd(rendering.slice.text.length());
            if(end>0) offset=Math.max(offset,section.points[section.slot(end-1)]);
        }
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
            if(activeStop>=0 && section.slot(at)!=activeStop) continue;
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
            ReaderDisplay.show(new AlertDialog.Builder(this).setTitle("书签").setItems(choices,(d,i)->{
                if(!ready || spread!=frame) return;
                int index=i==0?frame.left:frame.right;
                focusPage(index);
                Marks.Entry saved=fixedBookmark(index);
                if(saved==null) saveMark(0,0,"");
                else delete(saved);
            }).setNegativeButton("取消",null).create());
            return;
        }
        updateBookmark();
        if(visibleBookmark!=null) delete(visibleBookmark);
        else {
            int from=currentOffset();
            // Two inline TOC entries can share one sheet. A bookmark added
            // after a jump belongs to the chapter named in the header.
            if(activeStop>=0) from=Math.max(from,section.points[activeStop]);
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
            int limit=rendering.slice.excerptEnd(section,from,page.body.length());
            if(to>limit) {message("正文已变化，请重新选择原文");return false;}
            boolean added=Marks.add(this,book.id,page,from,to,note,limit);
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
        selection.finish(mode);
        word=new WordPanel.State(this,selected,after,example,book.title);
        reopenWord();
    }

    private void pageMoved() {
        noteVisit=null;
        jumped=true;
        completed=false;
        restoredY=scroll.getScrollY();
        restoredOffset=currentOffset();
        updateFooter();
        updateBookmark();
    }

    private android.app.Dialog passageDialog;
    private final Selection selection=new Selection();
    private final class Selection implements ActionMode.Callback,android.view.ViewTreeObserver.OnPreDrawListener {
        private ColumnTint precise;
        private ColumnHandles handles;
        private LinearLayout strip;
        private TextView previous,next;
        private TextView tool(String name,Runnable action) {
            TextView button=label(name,15,WHITE,true);
            button.setGravity(Gravity.CENTER);
            button.setSingleLine();
            button.setAutoSizeTextTypeUniformWithConfiguration(10,16,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            button.setOnClickListener(v->action.run());
            add(strip,button,0,FULL,name.length()==1?.72f:name.length()==3?1.3f:1);
            return button;
        }

        @Override public boolean onPreDraw() {
            Layout layout=prose.getLayout();
            int a=prose.getSelectionStart(),b=prose.getSelectionEnd();
            if(strip==null || layout==null || a<0 || b<0) return true;
            int from=Math.min(a,b),to=Math.max(a,b);
            int origin=scroll.getPaddingTop()+prose.getTop()+prose.getTotalPaddingTop()-scroll.getScrollY();
            int top=origin+layout.getLineTop(layout.getLineForOffset(from));
            int bottom=origin+layout.getLineBottom(layout.getLineForOffset(Math.max(from,to-1)));
            if(scroll.vertical && prose.getText() instanceof android.text.Spannable text) {
                // The selection toolbar stays upright. Inline offsets map to screen Y.
                int start=prose.getLeft()+prose.getTotalPaddingLeft();
                if(handles!=null) handles.position(layout,from,to,origin,start);
                int line=layout.getLineForOffset(from);
                boolean single=line==layout.getLineForOffset(Math.max(from,to-1));
                top=start+(single?Math.round(VerticalText.boundary(layout,text,line,from)):0);
                bottom=start+(single?Math.round(VerticalText.boundary(layout,text,line,to)):layout.getWidth());
                if(precise!=null && from<to && (text.getSpanStart(precise)!=from || text.getSpanEnd(precise)!=to)) {
                    text.setSpan(precise,from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    prose.invalidate();
                }
            }
            int upper=top-strip.getHeight()-dp(handles==null?10:28),lower=bottom+dp(handles==null?26:28);
            int limit=scroll.screenHeight()-strip.getHeight()-dp(4);
            int fallback=handles==null?limit:handles.freeEdge(dp(4),limit);
            strip.setTranslationY(upper>=dp(4)?upper:lower<=limit?lower:Math.max(0,fallback));
            if(previous!=null) {
                enable(previous,scroll.paginated() && from>=scroll.start() &&
                        (scroll.start()>0 || rendering.slice.previous>=0));
                enable(next,scroll.paginated() && to<=scroll.end() &&
                        (scroll.number()<scroll.total() || rendering.slice.next>=0));
            }
            return true;
        }
        private void enable(View button,boolean value) {
            if(value==button.isEnabled()) return;
            button.setEnabled(value);
            button.setAlpha(value?1f:.35f);
        }
        private void extend(ActionMode mode,boolean forward) {
            if(!ready || !scroll.paginated() || !(prose.getText() instanceof android.text.Spannable text)) return;
            int a=prose.getSelectionStart(),b=prose.getSelectionEnd();
            if(a<0 || b<0 || a==b) return;
            int from=Math.min(a,b),to=Math.max(a,b);
            if(forward?scroll.number()==scroll.total():scroll.number()==1) {
                var passage=rendering.slice.passage(page,section,from,to,forward);
                int first=passage==null?-1:ReaderPassagePanel.first(passage);
                if(first<0) {
                    message("无法跨页选取，请缩短选区或避开脚注和章节边界");
                    return;
                }
                int request=generation;
                selection.finish(mode);
                passageDialog=new android.app.Dialog(BookActivity.this);
                passageDialog.setOnDismissListener(d->{
                    if(passageDialog==d) passageDialog=null;
                });
                new ReaderPassagePanel(BookActivity.this,passageDialog,passage,first,(start,end,note)->{
                    if(!ready || request!=generation || !reading) {message("正文已变更，请重新选择");return;}
                    if(note) editNote(start,end);
                    else saveMark(start,end,"");
                });
                return;
            }
            if(forward && scroll.end()<text.length()) {
                to=scroll.end();
                while(to<text.length() && Character.isWhitespace(text.charAt(to))) to++;
                if(to==text.length()) return;
                to=Character.offsetByCodePoints(text,to,1);
            } else if(!forward && scroll.start()>0) {
                from=scroll.start();
                while(from>0 && Character.isWhitespace(text.charAt(from-1))) from--;
                if(from==0) return;
                from=Character.offsetByCodePoints(text,from,-1);
            } else return;
            int start=rendering.slice.raw(from),end=rendering.slice.rawEnd(to);
            if(page.bytes(end)-page.bytes(start)>Marks.QUOTE_BYTES && rendering.slice.excerptEnd(section,start,end)==end) {
                message("跨页选中文字太长，请缩短后重试");
                return;
            }
            if(!scroll.move(forward,false)) return;
            android.text.Selection.setSelection(text,from,to);
            pageMoved();
        }
        private static final int HIGHLIGHT=101, NOTE=102, FIND=103, LOOKUP=104;
        boolean beginColumn() {
            if(!ready || selecting || glyphPressAt==0 || !scroll.paginated() ||
                    SystemClock.uptimeMillis()-glyphPressAt>android.view.ViewConfiguration.getLongPressTimeout()+1000L ||
                    !(prose.getText() instanceof android.text.Spannable text)) return false;
            VerticalText.Hit hit=VerticalText.hit(prose.getLayout(),text,glyphX,glyphY);
            // Consume picture presses so TextView cannot select the underlying alt text.
            if(hit!=null && hit.picture()) return true;
            if(hit==null || hit.start()<scroll.start() || hit.end()>scroll.end()) return false;
            precise=new ColumnTint(selectionColor);
            prose.setHighlightColor(0);
            android.text.Selection.setSelection(text,hit.start(),hit.end());
            showTools(null);
            handles=new ColumnHandles(scroll,prose,strip);
            return true;
        }
        boolean dismissColumn() {
            if(handles==null) return false;
            handles.remove();
            handles=null;
            if(prose.getText() instanceof android.text.Spannable text) android.text.Selection.removeSelection(text);
            clear();
            return true;
        }
        void finish(ActionMode mode) {
            if(mode==null) dismissColumn();
            else mode.finish();
        }
        // Android's word selection can skip a private glyph and pick the
        // adjacent word. Only adjust a fresh press inside an actual glyph.
        // Native handles and subsequent range changes keep their normal behavior.
        private void selectWebGlyph() {
            if(chapterFont==null || scroll.vertical || glyphPressAt==0 ||
                    SystemClock.uptimeMillis()-glyphPressAt>android.view.ViewConfiguration.getLongPressTimeout()+1000L ||
                    !(prose.getText() instanceof android.text.Spannable text)) return;
            Layout layout=prose.getLayout();
            if(layout==null || glyphY<0 || glyphY>=layout.getHeight()) return;
            int line=layout.getLineForVertical((int)glyphY);
            if(glyphX<layout.getLineLeft(line) || glyphX>=layout.getLineRight(line)) return;
            int end=layout.getLineVisibleEnd(line);
            android.graphics.Path path=new android.graphics.Path();
            android.graphics.Region clip=new android.graphics.Region((int)glyphX,(int)glyphY,(int)glyphX+1,(int)glyphY+1);
            android.graphics.Region hit=new android.graphics.Region();
            for(int i=layout.getLineStart(line);i<end;i++) {
                if(!OnlineFont.special(text.charAt(i))) continue;
                layout.getSelectionPath(i,i+1,path);
                if(!hit.setPath(path,clip)) continue;
                android.text.Selection.setSelection(text,i,i+1);
                return;
            }
        }
        @Override public boolean onCreateActionMode(ActionMode mode,Menu menu) {
            if(selecting) return false;
            selectWebGlyph();
            showTools(mode);
            return true;
        }
        private void showTools(ActionMode mode) {
            selecting=true;
            glyphPressAt=0;
            BookActivity.this.menu.show(false);
            strip=row();
            strip.setBackground(fill(GREEN,12));
            android.widget.FrameLayout host=(android.widget.FrameLayout)scroll.getParent();
            boolean multiple=scroll.paginated() &&
                    (scroll.total()>1 || rendering.slice.previous>=0 || rendering.slice.next>=0);
            if(multiple) {
                previous=tool("‹",()->extend(mode,false));
                previous.setContentDescription("选至上页");
            }
            tool("划线",()->perform(mode,HIGHLIGHT));
            tool("写笔记",()->perform(mode,NOTE));
            tool("查词",()->perform(mode,LOOKUP));
            if(!extra()) tool("查全书",()->perform(mode,FIND));
            tool("复制",()->{ prose.onTextContextMenuItem(android.R.id.copy);selection.finish(mode); });
            if(multiple) {
                next=tool("›",()->extend(mode,true));
                next.setContentDescription("选至下页");
            }
            host.addView(strip,new android.widget.FrameLayout.LayoutParams(
                    Math.min(host.getWidth()-dp(12),dp(multiple?420:350)),dp(48),Gravity.TOP|Gravity.CENTER_HORIZONTAL));
            prose.getViewTreeObserver().addOnPreDrawListener(this);
        }
        @Override public boolean onPrepareActionMode(ActionMode mode,Menu menu) {
            // Native selection handles, with the same five actions on narrow screens.
            menu.clear();
            return true;
        }
        @Override public void onDestroyActionMode(ActionMode mode) {
            if(handles==null) clear();
        }
        private void clear() {
            if(precise!=null) {
                if(prose.getText() instanceof android.text.Spannable text) text.removeSpan(precise);
                prose.setHighlightColor(selectionColor);
                precise=null;
            }
            selecting=false;
            var observer=prose.getViewTreeObserver();
            if(observer.isAlive()) observer.removeOnPreDrawListener(this);
            if(strip!=null && strip.getParent() instanceof android.view.ViewGroup host) host.removeView(strip);
            strip=null;
            previous=next=null;
            prose.post(BookActivity.this::refreshPendingMarks);
        }
        @Override public boolean onActionItemClicked(ActionMode mode,MenuItem item) {
            return false;
        }
        private boolean perform(ActionMode mode,int id) {
            int a=prose.getSelectionStart(),b=prose.getSelectionEnd();
            int from=Math.min(a,b),to=Math.max(a,b);
            if(!ready || from<0 || to<=from || to>prose.length()) return true;
            if(id==LOOKUP) { lookupWord(mode,from,to);return true; }
            if(id==FIND) {
                String query=rendering.slice.text.substring(from,to).trim();
                if(query.isEmpty() || query.length()>ReaderFind.MAX_QUERY || query.indexOf('\ufffc')>=0) {
                    message("请选择不超过 128 个字符的正文");
                    return true;
                }
                selection.finish(mode);
                showFind(query);
                return true;
            }
            from=rendering.slice.raw(from);
            to=rendering.slice.rawEnd(to);
            if(to<=from) {message("请选择正文文字");return true;}
            boolean write=id==NOTE;
            if(rendering.slice.excerptEnd(section,from,to)<to) {
                var pieces=rendering.slice.excerpts(page,section,from,to);
                if(pieces.isEmpty()) {message("请选择正文文字");return true;}
                selection.finish(mode);
                chooseExcerpt(pieces,write);
                return true;
            }
            if(page.bytes(to)-page.bytes(from)>Marks.QUOTE_BYTES) {
                message("选中文字太长，请缩短后重试");
                return true;
            }
            selection.finish(mode);
            if(write) editNote(from,to);
            else saveMark(from,to,"");
            return true;
        }
    }

    private void chooseExcerpt(List<ReaderSlice.Excerpt> pieces,boolean write) {
        int request=generation;
        var dialog=new android.app.Dialog(this);
        passageDialog=dialog;
        dialog.setOnDismissListener(d->{ if(passageDialog==d) passageDialog=null; });
        ReaderExcerptPicker.show(this,dialog,page,pieces,write,part->{
            if(!ready || !reading || generation!=request) {message("正文已变更，请重新选择");return;}
            if(write) editNote(part.start(),part.end());
            else saveMark(part.start(),part.end(),"");
        });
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

    private final ReaderNotes readerNotes=new ReaderNotes();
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
            noteList.replace(readerNotes.items(book,titles,marks));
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
        // Inline edits need only the chapter already on screen.
        var outline=noteState!=null && (noteState.fromText() || noteState.range()!=null)?null:stops;
        resumeNotes=true;
        io.execute(()->{
            try {
                var entries=Marks.list(this,edition.id);
                readerNotes.prepare(books,edition,outline,entries);
                var items=readerNotes.items(edition,catalog,entries);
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

    @Override protected void onActivityResult(int request,int result,android.content.Intent data) {
        super.onActivityResult(request,result,data);
        themes.result(request,result,data);
    }

    private void updateReviewPage() {
        if(reviews!=null && reading && ready && page!=null)
            reviews.pageReady(book.online,page,!extra() && !previewingHit());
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
                updateReviewPage();
                displayMarks(readMarks());
                if(draft!=null) showFind(null);
                else reopenNotes();
                if(spread==null && !rendering.full) themes.resume();
                reopenWord();
            }
        }
        trackReading();
    }

    private boolean canCheckpoint() {
        return ready && reading && !isFinishing() && !isDestroyed() && !extra() &&
                !selecting && !prose.hasSelection() && !previewingHit();
    }

    private void scheduleCheckpoint() {
        if(!canCheckpoint()) return;
        if(checkpointPending) scroll.removeCallbacks(checkpoint);
        checkpointPending=scroll.postDelayed(checkpoint,600);
    }

    private void checkpointPosition() {
        if(canCheckpoint()) savePosition();
        else cancelCheckpoint();
    }

    private void cancelCheckpoint() {
        if(checkpointPending) scroll.removeCallbacks(checkpoint);
        checkpointPending=false;
    }

    private void savePosition() {
        cancelCheckpoint();
        if(previewingHit()) {
            // Going to the shelf explicitly accepts the visible result. Pausing,
            // changing typography or rotating during a search does not.
            if(!isFinishing() || !ready) return;
            jumped=true;
        }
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
            // Save the marker, but retain the visible note for resizing and activity recreation.
            if(noteVisit!=null && offset!=noteVisit.target) noteVisit=null;
            int saved=noteVisit==null?offset:noteVisit.source;
            int progress=noteVisit!=null || section.points.length>1?saved:seen;
            int pct=(int)(100*(chapter+progress/(double)length)/book.linearCount);
            books.resume(book,chapter,saved,completed?100:Math.min(99,Math.max(1,pct)),-1);
            Sync.saved(this,book,chapter,saved,completed);
            restoredY=scroll.getScrollY();
            restoredOffset=offset;
            jumped=false;
        }
    }

    @Override protected void onPause() {
        volumeKeys=0;
        if(passageDialog!=null) passageDialog.dismiss();
        if(reviews!=null) reviews.pause();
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
        cancelCheckpoint();
        pageIndex.close();
        themes.close();
        if(device!=null) device.close();
        if(sheetPanel!=null) sheetPanel.close();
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
