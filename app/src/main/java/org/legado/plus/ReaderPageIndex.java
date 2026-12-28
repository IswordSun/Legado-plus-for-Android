// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Build;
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
    private record Part(int start,int end,int pages) {}
    private record Chapter(List<Part> parts,int pages,boolean estimate) {}
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private Key current;
    private Future<?> task;
    private Table table;
    private String status;

    void cancel() {
        if(task!=null) task.cancel(true);
        task=null;
        current=null;
        table=null;
        status=null;
    }
    void retryMissing() { if(table!=null && table.chapters.length==0) cancel(); }
    void pause() { if(task!=null || status!=null) cancel(); }
    void close() { cancel(); worker.shutdownNow(); }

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

    String show(Page host,Books books,Books.Book book,List<String> titles,JSONArray navigation,
                ReaderImages images,ReadingStyle style,boolean simplified,ReaderViewport scroll,
                int chapter,RichPage visible,PageSpread spread,Runnable refresh) {
        if(spread!=null && book.allFixed()) return label(spread.first+1,spread.last+1,book.linearCount,false);
        boolean complete=spread==null && visible.sectionStart==0 && visible.sectionEnd<0 &&
                visible.slice.previous<0 && visible.slice.next<0;
        if(complete && book.linearCount==1) return label(scroll.number(),scroll.number(),scroll.total(),false);
        Key key=new Key(book,scroll.getWidth(),scroll.getHeight(),style,simplified);
        if(!key.equals(current)) {
            cancel();
            current=key;
            status="计算全书页码…";
            Measure measure=new Measure(host,books,key,titles,navigation,images);
            task=worker.submit(()->{
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                Table result;
                try { result=new Table(measure.scan(),book); }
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
        return table.position(chapter,visible,spread,scroll,complete);
    }

    // Keep prefix totals off the page-turn path. Correct a projection only
    // when a newly displayed chapter actually changes its page count.
    private static final class Table {
        final Chapter[] chapters;
        final long[] prefix;
        int estimates;

        Table(Chapter[] chapters,Books.Book book) {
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
                prefix[i+1]=prefix[i]+chapters[i].pages;
                if(chapters[i].estimate) estimates++;
            }
        }

        String position(int chapter,RichPage view,PageSpread spread,ReaderViewport scroll,boolean complete) {
            int n=chapters.length;
            if(spread!=null)
                return label(prefix[spread.first]+1,prefix[spread.last+1],prefix[n],estimates>0);
            Chapter here=chapters[chapter];
            int pages=scroll.total();
            long offset=0;
            long total=prefix[n];
            boolean unmatched=false;
            if(complete) {
                if(here.estimate) estimates--;
                if(here.estimate || here.pages!=pages) {
                    chapters[chapter]=new Chapter(java.util.Collections.emptyList(),pages,false);
                    if(pages!=here.pages)
                        for(int i=chapter+1;i<=n;i++) prefix[i]+=pages-here.pages;
                    total=prefix[n];
                }
            } else {
                // Multi-window chapters are indexed by original UTF-16 offsets,
                // never by the number of displayed or simplified characters.
                int raw=view.slice.raw(0);
                int end=view.slice.rawEnd(view.slice.text.length());
                boolean tail=view.slice.next<0 && view.sectionEnd<0;
                unmatched=true;
                for(Part p:here.parts) {
                    if(p.start==raw && p.end==end) {
                        total+=pages-p.pages;
                        unmatched=false;
                        break;
                    }
                    offset+=p.pages;
                }
                if(unmatched) {
                    // Unsampled chapter, or a rich section absent from the
                    // text-only projection. Respect both ends of the window.
                    int span=Math.max(1,end-raw);
                    offset=Math.round((double)pages*raw/span);
                    long projected=Math.max(here.pages,offset+pages+1);
                    total+=(tail?offset+pages:projected)-here.pages;
                }
            }
            long number=prefix[chapter]+offset+scroll.number();
            return label(number,number,total,estimates>0 || unmatched);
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
            gap=host.dp(22);
            float density=host.getResources().getDisplayMetrics().density;
            room=Math.max(1,key.height-style.verticalInset(true,key.height,density)
                    -style.verticalInset(false,key.height,density));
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
                    JSONObject doc=book.online!=null?ReaderFind.cached(host,book,i):
                            parser!=null?parser.page(i):new JSONObject();
                    if(doc==null) return new Chapter[0];
                    String name=titles.get(i);
                    String raw=book.online==null && parser==null?books.read(book,i):doc.getString("text");
                    TxtPosition p=new TxtPosition(book.id,book.address(i),name,raw,book.rich,false);
                    ChapterStops.Section section=outline.resolve(i,p,doc);
                    OnlineArt.Image[] paths=book.online==null?new OnlineArt.Image[0]:
                            OnlineArt.resolve(host,book.online,doc,false);
                    ArrayList<Part> parts=new ArrayList<>();
                    int pages=0;
                    for(int at=0;;) {
                        check();
                        RichPage view=new RichPage(p,doc,at,name,key.width,key.height,inset,em,images,null,
                                section,paths,key.style);
                        int count=measure(view);
                        parts.add(new Part(view.slice.raw(0),view.slice.rawEnd(view.slice.text.length()),count));
                        pages+=count;
                        int next=view.slice.next>=0?view.slice.next:view.sectionEnd;
                        if(next<0) break;
                        if(next<=at) throw new IOException("无效分页位置");
                        at=next;
                    }
                    result[i]=new Chapter(parts,pages,parser!=null);
                }
            }
            return result;
        }

        private int measure(RichPage view) throws IOException {
            if(view.full) return 1;
            int width=Math.max(1,key.width-2*inset);
            String name=key.simplified?Lexicon.readerText(host,view.heading):view.heading;
            Layout h=name.isEmpty()?null:heading.layout(name,width);
            Layout text=body.layout(view.displayedText(host,key.simplified),width);
            return ReaderViewport.count(h,text,gap,room);
        }
    }
}
