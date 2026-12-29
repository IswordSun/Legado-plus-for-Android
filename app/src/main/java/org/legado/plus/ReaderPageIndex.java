// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Build;
import android.content.SharedPreferences;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.widget.TextView;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Window-local page numbers. These never replace the document anchors used by WebDAV. */
final class ReaderPageIndex {
    // Don't parse an entire long serial just to paint a footer.
    private static final int SAMPLE=160;
    private record Key(Books.Book book,int width,int height,ReadingStyle style,boolean simplified) {}
    private record Scope(Key layout,int chapter,String document,int from,int until) {}
    private record Part(int start,int end,int pages) {}
    private record Window(int before,Chapter corrected) {}
    private record Chapter(List<Part> parts,int pages,boolean estimate) {
        // Only the UI thread updates these parts after the worker hands them
        // off. A late illustration can change the visible window's page count.
        Window locate(int start,int end,int actual) {
            int before=0;
            for(int i=0;i<parts.size();i++) {
                Part part=parts.get(i);
                if(part.start==start && part.end==end) {
                    if(actual==part.pages) return new Window(before,this);
                    parts.set(i,new Part(start,end,actual));
                    return new Window(before,new Chapter(parts,pages+actual-part.pages,false));
                }
                before+=part.pages;
            }
            return null;
        }
    }
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private Key current;
    private Future<?> task;
    private Table table;
    private Measure measure;
    private int failedChapter=-1;
    private String status;
    private Scope scope;
    private Future<?> localTask;
    private Chapter localPages;

    void cancel() {
        if(task!=null) task.cancel(true);
        task=null;
        current=null;
        table=null;
        measure=null;
        failedChapter=-1;
        status=null;
    }
    void retryMissing() { if(table!=null && table.chapters.length==0) cancel(); }
    void pause() {
        if(task!=null || status!=null) cancel();
        stopLocal();
    }
    void close() { stopLocal(); cancel(); worker.shutdownNow(); }

    private void stopLocal() {
        if(localTask==null) return;
        localTask.cancel(true);
        localTask=null;
        scope=null;
    }

    // Snapshot paint and line breaking on the UI thread. The worker never
    // measures a View or touches the visible selection, scroll or book state.
    private static final class Typeset {
        final TextPaint paint;
        final int breaks,hyphens;
        final float extra,scale;
        final boolean fallback;
        Typeset(TextView view) {
            paint=new TextPaint(view.getPaint());
            breaks=view.getBreakStrategy();
            hyphens=view.getHyphenationFrequency();
            extra=view.getLineSpacingExtra();
            scale=view.getLineSpacingMultiplier();
            fallback=Build.VERSION.SDK_INT>=28 && view.isFallbackLineSpacing();
        }
        Layout layout(CharSequence text,int width) {
            StaticLayout.Builder b=StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                    .setIncludePad(false).setLineSpacing(extra,scale).setBreakStrategy(breaks)
                    .setHyphenationFrequency(hyphens);
            if(Build.VERSION.SDK_INT>=28) b.setUseLineSpacingFromFallbacks(fallback);
            return b.build();
        }
    }

    private static String label(long first,long last,long total,boolean approximate) {
        return (approximate?"约 ":"")+first+(last>first?"–"+last:"")+" / "+total+" 页  ·  "+(100L*last/total)+"%";
    }

    // Count only the open TOC chapter. Ordinary chapters already have every
    // sheet in the viewport, so no background work or book scan is necessary.
    String local(Page host,Books books,Books.Book book,List<String> titles,JSONArray navigation,
                 ReaderImages images,ReadingStyle style,boolean simplified,ReaderViewport scroll,
                 int chapter,RichPage visible,TxtPosition source,JSONObject data,
                 ChapterStops.Section section,int slot,Runnable refresh) {
        int from=slot==0?0:section.points[slot],until=section.next(slot);
        ReaderSlice slice=visible.slice;
        ReaderViewport.Range range=scroll.range(slice,from,until);
        int pages=range.count();
        int number=Math.max(1,Math.min(pages,scroll.number()-range.first()));
        int start=slice.raw(0),end=slice.rawEnd(slice.text.length());
        if((slice.previous<0 || start<=from) && (slice.next<0 || until>=0 && slice.next>=until)) {
            stopLocal();
            return number+" / "+pages+" 页";
        }
        Key layout=new Key(book,scroll.getWidth(),scroll.getHeight(),style,simplified);
        Scope request=new Scope(layout,chapter,source.document,from,until);
        if(!request.equals(scope)) {
            stopLocal();
            scope=request;
            localPages=null;
            Measure scan=new Measure(host,books,layout,titles,navigation,images);
            localTask=worker.submit(()->{
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                Chapter result;
                try { result=scan.measureRange(chapter,source,data,section,false,from,until); }
                catch(IOException | RuntimeException failed) { result=null; }
                if(Thread.currentThread().isInterrupted()) return;
                Chapter finished=result;
                host.runOnUiThread(()->{
                    if(scope!=request || host.isFinishing() || host.isDestroyed()) return;
                    localTask=null;
                    localPages=finished;
                    refresh.run();
                });
            });
        }
        if(localPages!=null) {
            Window window=localPages.locate(start,end,pages);
            if(window!=null) {
                localPages=window.corrected;
                return (window.before+number)+" / "+localPages.pages+" 页";
            }
        }
        // Even during layout or if a font cannot be measured, never use the
        // containing document's percentage as a chapter reading position.
        int length=Math.max(1,(until<0?source.body.length():until)-from);
        long pct=100L*(slice.rawEnd(scroll.end())-from)/length;
        return Math.max(0,Math.min(100,pct))+"%";
    }

    String show(Page host,Books books,Books.Book book,List<String> titles,JSONArray navigation,
                ReaderImages images,ReadingStyle style,boolean simplified,ReaderViewport scroll,
                int chapter,RichPage visible,PageSpread spread,TxtPosition source,JSONObject data,
                ChapterStops.Section section,Runnable refresh) {
        stopLocal();
        if(spread!=null && book.allFixed()) return label(spread.first+1,spread.last+1,book.linearCount,false);
        boolean complete=spread==null && visible.sectionStart==0 && visible.sectionEnd<0 &&
                visible.slice.previous<0 && visible.slice.next<0;
        if(complete && book.linearCount==1) return label(scroll.number(),scroll.number(),scroll.total(),false);
        Key key=new Key(book,scroll.getWidth(),scroll.getHeight(),style,simplified);
        if(!key.equals(current)) {
            cancel();
            current=key;
            status="计算全书页码…";
            Measure scan=new Measure(host,books,key,titles,navigation,images);
            measure=scan;
            task=worker.submit(()->{
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                Table result;
                try { result=new Table(scan.scan(),scan); }
                catch(IOException | JSONException | RuntimeException failed) { result=null; }
                if(Thread.currentThread().isInterrupted()) return;
                Table finished=result;
                host.runOnUiThread(()->{
                    if(current!=key || host.isFinishing() || host.isDestroyed()) return;
                    task=null;
                    table=finished;
                    status=finished==null?"暂无法计算全书页码":
                            finished.chapters.length==0?"下载后显示全书页码":null;
                    refresh.run();
                });
            });
        }
        if(status!=null) return status;
        if(chapter!=failedChapter) failedChapter=-1;
        String label=table.position(chapter,visible,spread,scroll,complete);
        if(label!=null) return label;
        // A short tail is not representative of the rest of a long chapter.
        // Index just this open spine from its original data, off the UI thread.
        if(failedChapter==chapter) return "暂无法计算全书页码";
        if(task==null) {
            Table target=table;
            Measure scan=measure;
            task=worker.submit(()->{
                Chapter result;
                try { result=scan.chapter(chapter,source,data,section,false); }
                catch(IOException | RuntimeException failed) { result=null; }
                if(Thread.currentThread().isInterrupted()) return;
                Chapter finished=result;
                host.runOnUiThread(()->{
                    if(table!=target || host.isFinishing() || host.isDestroyed()) return;
                    task=null;
                    if(finished==null) failedChapter=chapter;
                    else target.replace(chapter,finished);
                    refresh.run();
                });
            });
        }
        return "计算全书页码…";
    }

    // Keep prefix totals off the page-turn path. Correct a projection only
    // when a newly displayed chapter actually changes its page count.
    private static final class Table {
        final Chapter[] chapters;
        final long[] prefix;
        final SharedPreferences hints;
        final String layoutKey;
        int estimates;

        Table(Chapter[] chapters,Measure scan) {
            Books.Book book=scan.key.book;
            // Only local books whose ID is the file digest can reuse counts.
            // Never reuse projections for a changing serial or another layout.
            hints=book.kindle && book.online==null && (chapters.length>SAMPLE || book.rich)
                    ?scan.host.getSharedPreferences("reader-page-hints",0):null;
            layoutKey=hints==null?null:Wire.digest(scan.layout)+":";
            var saved=hints==null?null:hints.getAll();
            this.chapters=chapters;
            prefix=new long[chapters.length+1];
            long pages=0;
            int samples=0;
            for(int i=0;i<chapters.length;i++) {
                if(chapters[i]!=null && !book.fixed(i)) {
                    pages+=chapters[i].pages;
                    samples++;
                }
            }
            double mean=samples==0?1:pages/(double)samples;
            int skipped=0;
            for(int i=0;i<chapters.length;i++) {
                if(chapters[i]==null) {
                    long prior=Math.round(mean*skipped);
                    int projected=(int)(Math.round(mean*++skipped)-prior);
                    chapters[i]=new Chapter(java.util.Collections.emptyList(),projected,true);
                }
                if(saved!=null && chapters[i].estimate && saved.get(layoutKey+i) instanceof Integer count
                        && count>0) {
                    // A count alone can't locate a window. Rebuild the parts if visited.
                    chapters[i]=new Chapter(java.util.Collections.emptyList(),count,true);
                }
                prefix[i+1]=prefix[i]+chapters[i].pages;
                if(chapters[i].estimate) estimates++;
            }
        }

        void replace(int chapter,Chapter value) {
            Chapter old=chapters[chapter];
            if(old.estimate && !value.estimate) {
                estimates--;
                if(hints!=null && old.pages!=value.pages) {
                    // Bounded device-only hints, no text or reading positions.
                    var saved=hints.getAll();
                    var edit=hints.edit();
                    String key=layoutKey+chapter;
                    if(saved.size()>=128 && !saved.containsKey(key))
                        edit.remove(saved.keySet().iterator().next());
                    edit.putInt(key,value.pages).apply();
                }
            }
            chapters[chapter]=value;
            int delta=value.pages-old.pages;
            if(delta!=0)
                for(int i=chapter+1;i<prefix.length;i++) prefix[i]+=delta;
        }

        String position(int chapter,RichPage view,PageSpread spread,ReaderViewport scroll,boolean complete) {
            int n=chapters.length;
            if(spread!=null)
                return label(prefix[spread.first]+1,prefix[spread.last+1],prefix[n],estimates>0);
            Chapter here=chapters[chapter];
            int pages=scroll.total();
            long offset=0;
            if(complete) {
                if(here.estimate || here.pages!=pages)
                    replace(chapter,new Chapter(java.util.Collections.emptyList(),pages,false));
            } else {
                // A text-only projection may omit pictures and styles that split
                // a rich chapter into different windows. Count the actual layout.
                if(here.estimate) return null;
                int raw=view.slice.raw(0);
                int end=view.slice.rawEnd(view.slice.text.length());
                Window window=here.locate(raw,end,pages);
                if(window==null) return "暂无法计算全书页码";
                if(window.corrected!=here) replace(chapter,window.corrected);
                offset=window.before;
            }
            long number=prefix[chapter]+offset+scroll.number();
            return label(number,number,prefix[n],estimates>0);
        }
    }

    private static final class Measure {
        final Page host;
        final Books books;
        final Key key;
        final List<String> titles;
        final JSONArray navigation;
        final ReaderImages images;
        final Typeset heading,body;
        final int inset,room,gap;
        final String layout;
        final float em;
        Measure(Page host,Books books,Key key,List<String> titles,JSONArray navigation,ReaderImages images) {
            this.host=host;
            this.books=books;
            this.key=key;
            this.titles=titles;
            this.navigation=navigation;
            this.images=images;
            ReadingStyle style=key.style;
            TextView text=host.label("",style.size(),Page.INK,false);
            text.setTextIsSelectable(true);
            style.applyTo(text);
            body=new Typeset(text);
            heading=new Typeset(host.label("",Math.max(20,style.size()*1.26f),Page.GREEN,true));
            inset=style.inset(host,key.width);
            em=style.em(host);
            gap=host.dp(ReadingStyle.HEADING_GAP);
            float density=host.getResources().getDisplayMetrics().density;
            room=Math.max(1,key.height-style.verticalInset(true,key.height,density)
                    -style.verticalInset(false,key.height,density));
            var config=host.getResources().getConfiguration();
            layout=key.book.id+"|"+key.book.format+"|"+key.book.linearCount+"|"+
                    key.width+"x"+key.height+"|"+key.style+"|"+key.simplified+"|"+inset+"|"+room+"|"+
                    em+"|"+config.densityDpi+"|"+config.getLocales().toLanguageTags()+"|"+Build.VERSION.SDK_INT;
        }

        private static void check() throws InterruptedIOException {
            if(Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        }

        Chapter[] scan() throws IOException,JSONException {
            Books.Book book=key.book;
            int n=book.linearCount;
            Chapter[] result=new Chapter[n];
            Chapter fixed=new Chapter(java.util.Collections.emptyList(),1,false);
            int flow=0;
            for(int i=0;i<n;i++) {
                check();
                if(book.fixed(i)) result[i]=fixed;
                else flow++;
                if(book.online!=null && !book.online.hasTextFile(i))
                    return new Chapter[0];
            }
            ChapterStops outline=new ChapterStops(n,navigation,book::logical);
            // The read-only parser omits embedded styles and art, so its
            // reflowable projections stay approximate until actually viewed.
            try(Books.SearchSession parser=book.rich?books.openSearch(book):null) {
                int seen=0,step=Math.max(1,(flow+SAMPLE-1)/SAMPLE);
                for(int i=0;i<n;i++) {
                    if(result[i]!=null || seen++%step!=0) continue;
                    check();
                    JSONObject doc=book.online!=null?books.cachedPage(book,i):
                            parser!=null?parser.page(i):new JSONObject();
                    if(doc==null) return new Chapter[0];
                    String name=titles.get(i);
                    String raw=book.online==null && parser==null?books.read(book,i):doc.getString("text");
                    TxtPosition p=new TxtPosition(book.id,book.address(i),name,raw,book.rich,false);
                    ChapterStops.Section section=outline.resolve(i,p,doc);
                    result[i]=chapter(i,p,doc,section,parser!=null);
                }
            }
            return result;
        }

        Chapter chapter(int index,TxtPosition p,JSONObject doc,ChapterStops.Section section,boolean estimate)
                throws IOException {
            return measureRange(index,p,doc,section,estimate,0,-1);
        }

        Chapter measureRange(int index,TxtPosition p,JSONObject doc,ChapterStops.Section section,boolean estimate,
                             int from,int until) throws IOException {
            Books.Book book=key.book;
            OnlineArt.Image[] paths=book.online==null?new OnlineArt.Image[0]:
                    OnlineArt.resolve(host,book.online,doc,false);
            ArrayList<Part> parts=new ArrayList<>();
            int pages=0;
            for(int at=from;;) {
                check();
                RichPage view=new RichPage(p,doc,at,titles.get(index),key.width,key.height,inset,em,images,null,
                        section,paths,key.style);
                int count=measure(view,from,until);
                parts.add(new Part(view.slice.raw(0),view.slice.rawEnd(view.slice.text.length()),count));
                pages+=count;
                int next=view.slice.next>=0?view.slice.next:view.sectionEnd;
                if(next<0 || until>=0 && next>=until) break;
                if(next<=at) throw new IOException("无效分页位置");
                at=next;
            }
            return new Chapter(parts,pages,estimate);
        }

        private int measure(RichPage view,int from,int until) throws IOException {
            if(view.full) return 1;
            int width=Math.max(1,key.width-2*inset);
            String name=key.simplified?Lexicon.readerText(host,view.heading):view.heading;
            Layout h=name.isEmpty()?null:heading.layout(name,width);
            Layout text=body.layout(view.displayedText(host,key.simplified),width);
            return ReaderViewport.count(h,text,gap,room,view.slice,from,until);
        }
    }
}
