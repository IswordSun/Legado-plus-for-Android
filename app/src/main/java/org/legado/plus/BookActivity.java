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
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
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
    private ScrollView scroll;
    private LinearLayout contents;
    private View titleGap;
    private int inset;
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
    private TextView title,prose,previous,next,count,bookmark;
    private List<String> titles;
    private TxtPosition page;
    private final List<Marks.Entry> bookmarks=new ArrayList<>();
    private final List<Integer> anchors=new ArrayList<>();
    private Marks.Entry visibleBookmark;
    private int chapter,restoredY,restoredOffset;
    private boolean ready,completed,jumped,reading;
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
        Sync.reading(this,id,true);
        reading=true;
        if(state==null) {
            long now=System.currentTimeMillis();
            prefs.edit().putString("last",id).putLong("last-user-open",now).apply();
            books.resume(book,-1,-1,0,now);
        }
        singlePage=prefs.getBoolean("single:"+id,false);
        LinearLayout root=root();
        LinearLayout head=row();
        head.setPadding(dp(6),0,dp(6),0);
        tool(head,"back","返回",this::onBackPressed);
        TextView name=line(book.title,16,INK,true);
        name.setGravity(Gravity.CENTER);
        add(head,name,0,AUTO,1);
        bookmark=footer("书签");
        action(bookmark,"添加书签",this::toggleBookmark);
        head.addView(bookmark,dp(52),dp(48));
        TextView notes=footer("笔记");
        action(notes,"书签与笔记",this::showMarks);
        head.addView(notes,dp(52),dp(48));
        download=new ImageView(this);
        download.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        action(download,null,this::keepBook);
        head.addView(download,dp(48),dp(48));
        showDownloadState();
        tool(head,"rows","目录",()->{
            if(!ready) return;
            new ReaderContents(this,book,titles,depths,navigation,chapter,page,data,readingOffset(),
                    (index,fragment)->load(index,0,null,fragment,false)).show();
        });
        root.addView(head,FULL,AUTO);
        rule(root);
        scroll=new ScrollView(this);
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(ready && spread!=null && (r-l!=or-ol || b-t!=ob-ot)) {
                scroll.removeCallbacks(resizePage);
                scroll.postDelayed(resizePage,120);
            }
        });
        scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->{
            updateBookmark();
            updateFooter();
        });
        contents=column();
        inset=Math.max(dp(22),(getResources().getDisplayMetrics().widthPixels-dp(640))/2);
        contents.setPadding(inset,dp(26),inset,dp(42));
        title=label("",24,GREEN,true);
        contents.addView(title);
        titleGap=new android.widget.Space(this);
        contents.addView(titleGap,1,dp(22));
        prose=label("",prefs.getInt("size",19),INK,false);
        prose.setTextIsSelectable(true);
        prose.setCustomSelectionActionModeCallback(new Selection());
        RichPage.enableTaps(prose);
        images=new ReaderImages(prose);
        prose.setLineSpacing(dp(5),1.23f);
        contents.addView(prose);
        scroll.addView(contents,FULL,AUTO);
        add(root,scroll,FULL,0,1);
        rule(root);
        LinearLayout bar=row();
        previous=footer("上一章");
        count=footer("");
        count.setAutoSizeTextTypeUniformWithConfiguration(10,15,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        next=footer("下一章");
        previous.setOnClickListener(v->step(false));
        next.setOnClickListener(v->step(true));
        for(TextView t:new TextView[]{previous,count,next}) add(bar,t,0,dp(54),1);
        root.addView(bar);
        completed=book.percent==100;
        if(state!=null) {
            bodyReturn=state.getIntArray("return");
            int[] trail=state.getIntArray("history");
            if(trail!=null) for(int i=0;i+1<trail.length;i+=2) history.addLast(new int[]{trail[i],trail[i+1]});
            completed=state.getBoolean("completed",completed);
        }
        scroll.post(()->{
            if(!isDestroyed() && !isFinishing()) {
                int index=state==null?book.chapter:state.getInt("chapter",book.chapter);
                int offset=prefs.getInt("offset:"+id,0);
                if(state!=null) offset=state.getInt("offset",offset);
                if(index<0 || index>=book.count || index>=book.linearCount && bodyReturn==null) load(0,0,null);
                else load(index,offset,null);
            }
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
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
        super.onSaveInstanceState(state);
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
    private void updateFooter() {
        if(!ready || prose.getLayout()==null) return;
        if(spread!=null) {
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
        if(slot==activeStop) return;
        activeStop=slot;
        boolean more=earlierSlice() || !extra() && (slot>0 || chapter>0);
        previous.setEnabled(more);
        previous.setAlpha(more?1:.35f);
        previous.setText(earlierSlice() || extra()?"上一段":"上一章");
        next.setText(laterSlice()?"下一段":extra()?"返回正文":
                section.next(slot)>=0 || chapter+1<book.linearCount?"下一章":"读完");
        count.setText(extra()?"附页":(section.first+slot)+" / "+section.total);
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
                JSONObject target=spread.hit(e.getX(),e.getY());
                if(target!=null) {
                    int physical=target.optInt("spine",-1);
                    if(physical>=0) {
                        focusPage(spread.pageAt(e.getX()));
                        link(physical,target.optString("fragment",""));
                    }
                } else if(e.getX()<spread.width*.24 || e.getX()>spread.width*.76) {
                    swipe((e.getX()>spread.width/2f)!=spread.rtl);
                } else chooseLayout();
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

    private void showDownloadState() {
        download.setImageResource(book.temporary?R.drawable.ic_cloud_download:R.drawable.ic_cloud_saved);
        download.setContentDescription(book.temporary?"下载到本机":"已下载");
    }

    private void keepBook() {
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
        if(ready && extra()) returnToBody();
        else if(ready && !history.isEmpty()) {
            int[] ref=history.pop();
            load(ref[0],ref[1],null);
        } else finish();
    }

    private void load(int index,int position,Marks.Entry target) {
        load(index,position,target,"",false);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow) {
        load(index,position,target,fragment,follow,singlePage);
    }

    private void load(int index,int position,Marks.Entry target,String fragment,boolean follow,boolean single) {
        if(index<0 || titles!=null && index>=titles.size()) {message("章节不存在");return;}
        int request=++generation;
        scroll.removeCallbacks(resizePage);
        boolean fixed=book.fixed(index);
        boolean reuse=!fixed && page!=null && chapter==index;
        boolean openingExtra=index>=book.linearCount;
        if(openingExtra && page!=null && !extra()) savePosition();
        int[] origin=page!=null && !extra() && (follow || openingExtra)?new int[]{chapter,readingOffset()}:null;
        int width=scroll.getWidth(),height=scroll.getHeight();
        float size=prose.getTextSize();
        ready=false;
        count.setText("读取中");
        io.execute(()->{
            try {
                List<String> toc=titles==null?books.chapters(book):titles;
                JSONArray nav=titles==null && book.rich?books.navigation(book):navigation;
                int[] levels=titles==null && book.rich && (nav==null || nav.length()==0)?books.depths(book):depths;
                String name=toc.get(index);
                JSONObject doc=reuse?data:fixed?books.page(book,index,width,height,single):
                        book.rich?books.page(book,index):new JSONObject();
                PageSpread frame=fixed?new PageSpread(doc,index,book.count,book.linearCount,width,height):null;
                String raw=reuse?page.raw:book.rich?doc.getString("text"):books.read(book,index);
                TxtPosition p=reuse?page:new TxtPosition(book.id,book.spine(index),name,raw,book.rich,fixed);
                ChapterStops outline=stops==null?new ChapterStops(book.linearCount,nav,book::logical):stops;
                ChapterStops.Section part=reuse?section:outline.resolve(index,p,doc);
                int at=fixed?0:target!=null?target.locate(p):!fragment.isEmpty()?RichPage.anchor(doc,p,fragment):
                        position==LAST_STOP?part.last():position;
                if(at<0) {
                    loadFailed(request,target==null?"没有找到链接位置":"正文已变化，无法准确定位");
                    return;
                }
                RichPage view=new RichPage(p,doc,at,name,width,height,inset,size,images,this,part);
                List<Marks.Entry> saved=readMarks();
                runOnUiThread(()->{
                    if(request!=generation || isDestroyed() || isFinishing()) return;
                    if(fixed && (width!=scroll.getWidth() || height!=scroll.getHeight())) {
                        load(index,position,target,fragment,follow,single);
                        return;
                    }
                    if(openingExtra && origin!=null) bodyReturn=origin;
                    else if(origin!=null) {
                        if(history.size()==32) history.removeLast();
                        history.push(origin);
                    }
                    if(!openingExtra) {
                        boolean returning=bodyReturn!=null && bodyReturn[0]==index && bodyReturn[1]==at;
                        if(page!=null && !returning && (!fixed || index!=chapter)) {jumped=true;completed=false;}
                        bodyReturn=null;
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
                        RichPage.enableTaps(prose);
                        count.setOnClickListener(null);
                        count.setClickable(false);
                        count.setForeground(null);
                        count.setContentDescription(null);
                    }
                    spread=frame;
                    page=p;
                    data=doc;
                    stops=outline;
                    section=part;
                    rendering=view;
                    titles=toc;
                    depths=levels;
                    navigation=nav;
                    chapter=index;
                    title.setText(view.heading);
                    title.setVisibility(view.heading.isEmpty()?View.GONE:View.VISIBLE);
                    titleGap.setVisibility(view.heading.isEmpty()?View.GONE:View.INVISIBLE);
                    if(view.full) contents.setPadding(0,0,0,0);
                    else contents.setPadding(inset,dp(26),inset,dp(42));
                    prose.setLineSpacing(view.full?0:dp(5),view.full?1:1.23f);
                    displayMarks(saved);
                    prose.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                        @Override public boolean onPreDraw() {
                            prose.getViewTreeObserver().removeOnPreDrawListener(this);
                            if(request!=generation || isDestroyed() || isFinishing()) return true;
                            Layout layout=prose.getLayout();
                            int local=view.slice.offset(at);
                            int line=layout.getLineForOffset(local);
                            scroll.scrollTo(0,local==0?0:prose.getTop()+layout.getLineTop(line));
                            restoredY=scroll.getScrollY();
                            restoredOffset=Math.min(at,page.body.length());
                            ready=true;
                            pageReadyAt=SystemClock.uptimeMillis();
                            activeStop=-1;
                            updateFooter();
                            updateBookmark();
                            if(fixed && (width!=scroll.getWidth() || height!=scroll.getHeight())) scroll.post(resizePage);
                            return true;
                        }
                    });
                });
            } catch(IOException | JSONException | RuntimeException e) {
                loadFailed(request,"章节读取失败，请检查本机副本");
            }
        });
    }

    private void loadFailed(int request,String reason) {
        runOnUiThread(()->{
            if(request!=generation || isDestroyed() || isFinishing()) return;
            message(reason);
            if(page==null) {finish();return;}
            ready=true;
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

    private void displayMarks(List<Marks.Entry> marks) {
        bookmarks.clear();
        anchors.clear();
        ReaderSlice slice=rendering.slice;
        SpannableString text=new SpannableString(rendering.content);
        for(Marks.Entry entry:marks) {
            if(spread!=null) {
                if(entry.bookmark() && (entry.index==book.spine(spread.first) ||
                        entry.index==book.spine(spread.last))) bookmarks.add(entry);
                continue;
            }
            if(entry.index!=book.spine(chapter)) continue;
            int from=entry.locate(page);
            if(from<0) continue;
            if(entry.bookmark()) {
                if(!slice.contains(from)) continue;
                bookmarks.add(entry);
                anchors.add(from);
            } else if(page.body.startsWith(entry.quote,from)) {
                int to=slice.offset(from+entry.quote.length());
                from=slice.offset(from);
                if(to<=from) continue;
                text.setSpan(new UnderlineSpan(),from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if(!entry.note.isEmpty()) text.setSpan(new BackgroundColorSpan(0xffffeac7),
                        from,to,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        prose.setText(text);
        if(ready) prose.post(this::updateBookmark);
    }

    private int currentOffset() {
        if(spread!=null) return 0;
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
        int y=scroll.getScrollY()-prose.getTop()+scroll.getHeight()-1;
        int to=rendering.slice.rawEnd(layout.getLineEnd(layout.getLineForVertical(y)));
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
        bookmark.setText(found==null?"书签":"已标");
        bookmark.setContentDescription(found==null?"添加书签":"移除书签");
        bookmark.setTextColor(found==null?GREEN:ORANGE);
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

    private String quote(Marks.Entry entry) {
        int index=book.logical(entry.index);
        return entry.bookmark() && book.fixed(index)?"第 "+(index+1)+" 页":entry.quote;
    }

    private boolean saveMark(int from,int to,String note) {
        try {
            boolean added=Marks.add(this,book.id,page,from,to,note);
            displayMarks(readMarks());
            message(!added?"已保存过这条批注":from==to?"已添加书签":note.isEmpty()?"已划线":"笔记已保存");
            return true;
        } catch(JSONException invalid) {
            message("无法保存批注，请检查内容长度和批注数量");
            return false;
        }
    }

    private void delete(Marks.Entry entry) {
        try {
            Marks.remove(this,book.id,entry);
            displayMarks(readMarks());
            message(entry.bookmark()?"已移除书签":"已删除批注");
        } catch(JSONException invalid) { message("无法删除批注"); }
    }

    private final class Selection implements ActionMode.Callback {
        private static final int HIGHLIGHT=101, NOTE=102;
        @Override public boolean onCreateActionMode(ActionMode mode,Menu menu) {
            menu.add(0,HIGHLIGHT,0,"划线").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            menu.add(0,NOTE,1,"写笔记").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
            return true;
        }
        @Override public boolean onPrepareActionMode(ActionMode mode,Menu menu) { return false; }
        @Override public void onDestroyActionMode(ActionMode mode) {}
        @Override public boolean onActionItemClicked(ActionMode mode,MenuItem item) {
            if(item.getItemId()!=HIGHLIGHT && item.getItemId()!=NOTE) return false;
            int a=prose.getSelectionStart(),b=prose.getSelectionEnd();
            int from=Math.min(a,b),to=Math.max(a,b);
            if(!ready || from<0 || to<=from || to>prose.length()) return true;
            from=rendering.slice.raw(from);
            to=rendering.slice.rawEnd(to);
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
        EditText editor=new EditText(this);
        editor.setHint("输入你的想法");
        editor.setMinLines(2);
        editor.setMaxLines(6);
        editor.setGravity(Gravity.TOP);
        LinearLayout box=column();
        box.setPadding(dp(22),dp(12),dp(22),0);
        TextView quote=label(page.body.substring(from,to),15,SUB,false);
        quote.setMaxLines(3);
        box.addView(quote);
        box.addView(editor);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("写笔记").setView(box)
                .setNegativeButton("取消",null).setPositiveButton("保存",null).create();
        dialog.setOnShowListener(d->{
            editor.requestFocus();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                String value=editor.getText().toString().trim();
                if(value.isEmpty()) {editor.setError("请输入笔记内容");return;}
                if(value.getBytes(UTF_8).length>256) {
                    editor.setError("笔记过长，最多约 85 个汉字");
                    return;
                }
                if(saveMark(from,to,value)) dialog.dismiss();
            });
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void showMarks() {
        if(!ready) return;
        List<Marks.Entry> marks=readMarks();
        if(marks.isEmpty()) {
            new AlertDialog.Builder(this).setTitle("书签与笔记")
                .setMessage("点顶部「书签」收藏当前页。长按正文选中文字，即可划线或写笔记。")
                .setPositiveButton("知道了",null).show();
            return;
        }
        String[] rows=new String[marks.size()];
        for(int i=0;i<rows.length;i++) {
            Marks.Entry e=marks.get(i);
            String type=e.bookmark()?"书签":e.note.isEmpty()?"划线":"笔记";
            int index=book.logical(e.index);
            String chapterTitle=index>=0 && index<titles.size()?titles.get(index):"原章节不可用";
            String preview=(e.note.isEmpty()?quote(e):e.note).replace('\n',' ').trim();
            if(preview.codePointCount(0,preview.length())>32)
                preview=preview.substring(0,preview.offsetByCodePoints(0,32))+"…";
            rows[i]=type+" · "+chapterTitle+"\n"+preview;
        }
        new AlertDialog.Builder(this).setTitle("书签与笔记").setItems(rows,(d,i)->detail(marks.get(i)))
                .setNegativeButton("关闭",null).show();
    }

    private void detail(Marks.Entry e) {
        AlertDialog.Builder dialog=new AlertDialog.Builder(this)
                .setTitle(e.bookmark()?"书签":e.note.isEmpty()?"划线":"笔记")
                .setMessage(quote(e)+(e.note.isEmpty()?"":"\n\n"+e.note))
                .setNegativeButton("返回",(d,i)->showMarks())
                .setNeutralButton("删除",(d,i)->new AlertDialog.Builder(this)
                    .setMessage("确定删除这条批注吗？")
                    .setPositiveButton("删除",(confirm,button)->delete(e))
                    .setNegativeButton("取消",null).show());
        int index=book.logical(e.index);
        if(index>=0 && index<titles.size())
            dialog.setPositiveButton("定位",(d,i)->load(index,0,e));
        dialog.show();
    }

    @Override protected void onResume() {
        super.onResume();
        if(book!=null && !reading) {
            Sync.reading(this,book.id,true);
            reading=true;
            if(ready) displayMarks(readMarks());
        }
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
            int seen=rendering.slice.rawEnd(layout.getLineEnd(layout.getLineForVertical(y+scroll.getHeight())));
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
        savePosition();
        if(reading) {
            Sync.reading(this,book.id,false);
            reading=false;
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        generation++;
        if(scroll!=null) scroll.removeCallbacks(resizePage);
        io.shutdownNow();
        if(images!=null) images.close();
        super.onDestroy();
    }
}
