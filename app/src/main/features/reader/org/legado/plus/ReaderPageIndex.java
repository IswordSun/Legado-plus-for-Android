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
    private record Scope(Key layout,ChapterStops.Span files,int number,String document,int from,int until) {}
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
    private LocalPages localPages;

    // Only retain counts and window boundaries, never adjacent books' page data.
    private static final class LocalPages {
        final Chapter[] files;
        final long[] prefix;
        LocalPages(Chapter[] files) {
            this.files=files;
            prefix=new long[files.length+1];
            for(int i=0;i<files.length;i++) prefix[i+1]=prefix[i]+files[i].pages;
        }
        String label(int index,int start,int end,int number,int pages) {
            Chapter file=files[index];
            Window window=file.locate(start,end,pages);
            if(window==null) return null;
            int delta=window.corrected.pages-file.pages;
            if(delta!=0) {
                files[index]=window.corrected;
                for(int i=index+1;i<prefix.length;i++) prefix[i]+=delta;
            }
            return (prefix[index]+window.before+number)+" / "+prefix[files.length]+" 页";
        }
    }
    private Columns openColumns;

    // Called on the UI thread. Each worker owns its own metrics and cut cache.
    Columns columns(Page host,Books.Book book,int width,int height,ReadingStyle style,boolean simplified) {
        if(!book.rich) return null;
        Key key=new Key(book,width,height,style,simplified);
        if(openColumns==null || !openColumns.key.equals(key)) {
            TextView text=host.label("",style.size(),Page.INK,false);
            text.setTextIsSelectable(true);
            style.applyTo(text);
            openColumns=new Columns(host,key,new Typeset(text));
        }
        return openColumns;
    }

    // Vertical glyph spans are deliberately bounded. Carry the last partial
    // sheet into the next window instead of exposing the memory limit as a
    // page break. Keep only raw offsets and page counts, never text or bitmaps.
    static final class Columns {
        private final Page host;
        private final Key key;
        private final Typeset body;
        private final int inline,across,inset;
        private final float em;
        private final String layout;
        private String hint;
        private boolean exactLayout;
        private SharedPreferences hints;
        private String document,chapter;
        private RichPage.Bounds bounds;
        private final java.util.TreeMap<Integer,ReaderSlice.Window> windows=new java.util.TreeMap<>();
        private final java.util.HashMap<Integer,Part> measured=new java.util.HashMap<>();
        private final java.util.HashMap<Integer,ReaderViewport.ColumnFit> uniform=new java.util.HashMap<>();

        // The reader loader and footer worker share complete window counts.
        // Only immutable raw coordinates and counts cross threads, not spans,
        // layouts, paints, bitmaps or a reference to the entire document.
        private record Prefix(String chapter,String document,RichPage.Bounds bounds,
                              java.util.concurrent.ConcurrentSkipListMap<Integer,Part> parts) {}
        private volatile Prefix prefix;

        Layout layout(RichPage view) throws IOException {
            return body.layout(view.displayedText(host,key.simplified),inline,false);
        }

        private ReaderViewport.ColumnFit fit(RichPage view) throws IOException {
            int length=view.content.length();
            boolean reuse=!key.simplified && view.vertical && VerticalText.uniform(view.content);
            if(reuse && uniform.containsKey(length)) return uniform.get(length);
            Layout text=layout(view);
            var result=ReaderViewport.columns(text,across);
            if(reuse && uniform.size()<32) uniform.put(length,result);
            return result;
        }

        Columns(Page host,Key key,Typeset body) {
            this.host=host;
            this.key=key;
            this.body=body;
            inset=key.style.inset(host,key.width);
            em=key.style.em(host);
            float density=host.getResources().getDisplayMetrics().density;
            inline=Math.max(1,key.height-key.style.verticalInset(true,key.height,density)
                    -key.style.verticalInset(false,key.height,density));
            across=Math.max(1,key.width-2*inset);
            var config=host.getResources().getConfiguration();
            // Rebuild both window cuts and totals for the new gloss boundaries.
            layout="columns22|"+key.book.id+"|"+key.book.format+"|"+key.book.linearCount+"|"+
                    key.width+"x"+key.height+"|"+key.style+"|"+key.simplified+"|"+inset+"|"+inline+"|"+
                    em+"|"+config.densityDpi+"|"+config.getLocales().toLanguageTags()+"|"+Build.VERSION.SDK_INT;
        }

        // Only remember exact layouts of immutable local books. The search
        // parser omits art and styles and must never seed the reading cache.
        private void restore(TxtPosition p,int begin,int end,boolean exact) {
            hint=null;
            if(!exact || !key.book.kindle || key.book.online!=null || end-begin<=ReaderSlice.COLUMN_CHARS)
                return;
            hint=Wire.digest("counts1|"+layout+"|"+chapter+"|"+document+"|"+begin+"|"+end);
            hints=host.getSharedPreferences("reader-column-breaks",0);
            String offsets=checkedOffsets(hints.getAll().get(hint));
            if(offsets==null) return;
            int previous=-1;
            try {
                String[] fields=offsets.split(",");
                if(fields.length>4096) return;
                for(String field:fields) {
                    int split=field.indexOf(':');
                    if(split<1) throw new NumberFormatException();
                    int cut=Integer.parseInt(field.substring(0,split));
                    int pages=Integer.parseInt(field.substring(split+1));
                    if(cut<=begin || cut>end || pages<0 || pages>Math.min(ReaderSlice.COLUMN_CHARS,cut-begin)
                            || cut<p.body.length() && Character.isLowSurrogate(p.body.charAt(cut)))
                        throw new NumberFormatException();
                    windows.put(begin,new ReaderSlice.Window(previous,begin,cut,cut==end?-1:cut));
                    if(pages>0) measured.put(begin,new Part(begin,cut,pages));
                    previous=begin;
                    begin=cut;
                }
            } catch(NumberFormatException invalid) {
                windows.clear();
                measured.clear();
            }
        }

        private String checkedOffsets(Object entry) {
            if(!(entry instanceof String value) || value.length()<=64 || value.length()>65536) return null;
            String offsets=value.substring(64);
            return value.startsWith(Wire.digest(hint+offsets))?offsets:null;
        }

        // Save at exponentially spaced intervals and at the end, so a long
        // chapter doesn't rewrite its entire list on every forward turn.
        private void remember(boolean last) {
            int n=windows.size();
            if(hint==null || n==0 || n>4096 || !last && (n<16 || (n&(n-1))!=0)) return;
            StringBuilder offsets=new StringBuilder();
            for(var window:windows.values()) {
                Part part=measured.get(window.start());
                int pages=part!=null && part.end==window.limit()?part.pages:0;
                offsets.append(window.limit()).append(':').append(pages).append(',');
            }
            if(offsets.length()>65536-64) return;
            synchronized(Columns.class) {
                var saved=hints.getAll();
                String prior=checkedOffsets(saved.get(hint));
                if(prior!=null && (prior.contentEquals(offsets) || prior.length()>offsets.length())) return;
                var edit=hints.edit();
                if(saved.size()>=16 && !saved.containsKey(hint))
                    edit.remove(saved.keySet().iterator().next());
                edit.putString(hint,Wire.digest(hint+offsets)+offsets).apply();
            }
        }

        private void prepare(TxtPosition p,RichPage.Bounds range,boolean exact,boolean publish) {
            int begin=range.start(),end=range.end()<0?p.body.length():range.end();
            if(!range.equals(bounds) || !p.document.equals(document) || !p.chapter.equals(chapter)
                    || exact!=exactLayout) {
                windows.clear();
                measured.clear();
                bounds=range;
                document=p.document;
                chapter=p.chapter;
                exactLayout=exact;
                restore(p,begin,end,exact);
                Prefix prior=prefix;
                if(exact && key.book.online==null && prior!=null && prior.chapter.equals(chapter)
                        && prior.document.equals(document) && prior.bounds.equals(bounds)) {
                    // Resume only a contiguous prefix. A partial or interrupted
                    // scan never invents the starting position of another window.
                    int prev=-1;
                    for(Part part:prior.parts.values()) {
                        if(part.start!=(prev<0?begin:windows.get(prev).limit())) break;
                        windows.put(part.start,new ReaderSlice.Window(prev,part.start,part.end,part.end==end?-1:part.end));
                        measured.put(part.start,part);
                        prev=part.start;
                    }
                } else {
                    prefix=publish && exact && key.book.online==null?
                            new Prefix(chapter,document,bounds,new java.util.concurrent.ConcurrentSkipListMap<>()):null;
                }
            }
        }

        private void counted(Part part,RichPage view,int from,int until) {
            if(!exactLayout || key.book.online!=null || from>part.start || until>=0 && until<part.end) return;
            var window=windows.get(part.start);
            if(window!=null && window.limit()==part.end && view.slice.illustrations.isEmpty()) {
                measured.put(part.start,part);
                if(prefix!=null) prefix.parts.put(part.start,part);
            }
            if(view.slice.next<0) remember(true);
        }

        RichPage page(TxtPosition p,JSONObject doc,int at,String title,ReaderImages images,
                      RichPage.Actions actions,ChapterStops.Section section,OnlineArt.Image[] paths,
                      boolean exact) throws IOException {
            RichPage.Bounds range=RichPage.bounds(p,section,at,doc);
            prepare(p,range,exact,actions!=null);
            int begin=range.start(),end=range.end()<0?p.body.length():range.end();
            int previous=-1;
            var cached=windows.floorEntry(at);
            if(cached!=null && cached.getKey()>=begin) {
                ReaderSlice.Window hit=cached.getValue();
                if(at<hit.limit() || hit.following()<0)
                    return new RichPage(p,doc,at,title,key.width,key.height,inset,em,images,actions,range,paths,key.style,hit);
                previous=hit.start();
                begin=hit.limit();
            }
            for(;;) {
                Measure.check();
                // The footer may have finished the next windows while the
                // current page was on screen. Never wait for it or skip a gap.
                Part ready=actions!=null && prefix!=null?prefix.parts.get(begin):null;
                if(ready!=null && ready.end>begin && ready.end<=end) {
                    var hit=new ReaderSlice.Window(previous,begin,ready.end,ready.end==end?-1:ready.end);
                    windows.put(begin,hit);
                    measured.put(begin,ready);
                    if(at<ready.end || ready.end==end)
                        return new RichPage(p,doc,at,title,key.width,key.height,inset,em,images,actions,range,paths,key.style,hit);
                    previous=begin;
                    begin=ready.end;
                    continue;
                }
                var window=new ReaderSlice.Window(previous,begin,end,-1);
                RichPage probe=new RichPage(p,doc,begin,title,key.width,key.height,inset,em,images,
                        actions,range,paths,key.style,window);
                int cut=probe.slice.next;
                if(cut<0) {
                    windows.put(begin,window);
                    return probe;
                }
                var fit=fit(probe);
                int last=fit.lastStart();
                if(last>0 && last<probe.slice.text.length()) {
                    int boundary=probe.slice.raw(last);
                    if(boundary>begin && boundary<cut) {
                        cut=boundary;
                        if(probe.slice.raw(0)==begin && probe.slice.rawEnd(last)==cut
                                && probe.slice.illustrations.isEmpty() && key.book.online==null) {
                            Part part=new Part(begin,cut,fit.pages()-1);
                            measured.put(begin,part);
                            if(prefix!=null && actions!=null) prefix.parts.put(begin,part);
                        }
                    }
                }
                if(cut<=begin) throw new IOException("竖排分页位置无效");
                var complete=new ReaderSlice.Window(previous,begin,cut,cut);
                windows.put(begin,complete);
                remember(false);
                if(at<cut) return new RichPage(p,doc,at,title,key.width,key.height,inset,em,images,
                        actions,range,paths,key.style,complete);
                previous=begin;
                begin=cut;
            }
        }
    }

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
        Layout layout(CharSequence text,int width,boolean prose) {
            boolean legacy=prose && Build.VERSION.SDK_INT<35;
            if(legacy) text=ProseAlignment.legacy(text,paint,width);
            StaticLayout.Builder b=StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                    .setIncludePad(false).setLineSpacing(extra,scale)
                    .setBreakStrategy(legacy?Layout.BREAK_STRATEGY_SIMPLE:breaks)
                    .setHyphenationFrequency(legacy?Layout.HYPHENATION_FREQUENCY_NONE:hyphens)
                    .setJustificationMode(ProseAlignment.mode(prose));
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
                 ChapterStops stops,ChapterStops.Section section,int slot,Runnable refresh) {
        int from=slot==0?0:section.points[slot],until=section.next(slot);
        ReaderSlice slice=visible.slice;
        ReaderViewport.Range range=scroll.range(slice,from,until);
        int pages=range.count();
        int number=Math.max(1,Math.min(pages,scroll.number()-range.first()));
        int start=slice.raw(0),end=slice.rawEnd(slice.text.length());
        int ordinal=section.number(slot);
        ChapterStops.Span files=stops.span(chapter,ordinal);
        boolean continued=files.limit()-files.first()>1;
        if(!continued && visible.sectionStart<=from && (visible.sectionEnd<0 || until>=0 && visible.sectionEnd>=until)
                && (slice.previous<0 || start<=from) && (slice.next<0 || until>=0 && slice.next>=until)) {
            stopLocal();
            return number+" / "+pages+" 页";
        }
        Key layout=new Key(book,scroll.screenWidth(),scroll.screenHeight(),style,simplified);
        // The files in a numbered local publication share an immutable book id.
        // Turning onto a continuation must not cancel and restart its measurement.
        Scope request=continued?new Scope(layout,files,ordinal,"",0,-1):
                new Scope(layout,files,ordinal,source.document,from,until);
        if(!request.equals(scope)) {
            stopLocal();
            scope=request;
            localPages=null;
            Measure scan=new Measure(host,books,layout,titles,navigation,images);
            if(visible.vertical && openColumns!=null && layout.equals(openColumns.key))
                scan.columns.prefix=openColumns.prefix;
            localTask=worker.submit(()->{
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
                LocalPages result;
                try { result=scan.local(request,chapter,source,data,section,from,until); }
                catch(IOException | RuntimeException failed) { result=null; }
                if(Thread.currentThread().isInterrupted()) return;
                LocalPages finished=result;
                host.runOnUiThread(()->{
                    if(scope!=request || host.isFinishing() || host.isDestroyed()) return;
                    localTask=null;
                    localPages=finished;
                    refresh.run();
                });
            });
        }
        if(localPages!=null) {
            String label=localPages.label(chapter-files.first(),start,end,number,pages);
            if(label!=null) return label;
        }
        if(continued) return localTask!=null?"计算页码…":"本节 "+number+" / "+pages+" 页";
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
        Key key=new Key(book,scroll.screenWidth(),scroll.screenHeight(),style,simplified);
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
        final Columns columns;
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
            columns=new Columns(host,key,body);
            heading=new Typeset(host.label("",Math.max(20,style.size()*1.26f),Page.GREEN,true));
            inset=style.inset(host,key.width);
            em=style.em(host);
            gap=host.dp(ReadingStyle.HEADING_GAP);
            float density=host.getResources().getDisplayMetrics().density;
            room=Math.max(1,key.height-style.verticalInset(true,key.height,density)
                    -style.verticalInset(false,key.height,density));
            layout=columns.layout;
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

        LocalPages local(Scope request,int chapter,TxtPosition source,JSONObject data,
                         ChapterStops.Section section,int from,int until) throws IOException {
            int first=request.files.first(),limit=request.files.limit();
            Chapter[] files=new Chapter[limit-first];
            ChapterStops outline=null;
            for(int i=first;i<limit;i++) {
                check();
                if(i==chapter) {
                    files[i-first]=measureRange(i,source,data,section,false,from,until);
                } else if(key.book.fixed(i)) {
                    files[i-first]=new Chapter(java.util.Collections.emptyList(),1,false);
                } else {
                    // Full cached layout retains the publisher's fonts and illustrations.
                    if(outline==null) outline=new ChapterStops(key.book.linearCount,navigation,key.book::logical);
                    JSONObject doc=books.cachedPage(key.book,i);
                    if(doc==null) throw new IOException("未缓存正文");
                    TxtPosition p=new TxtPosition(key.book.id,key.book.address(i),titles.get(i),
                            doc.optString("text"),key.book.rich,false);
                    var part=outline.resolve(i,p,doc);
                    int slot=part.points.length-1;
                    if(part.number(slot)!=request.number || outline.shared(i) && part.numbers==null)
                        throw new IOException("章节位置不可用");
                    files[i-first]=measureRange(i,p,doc,part,false,slot==0?0:part.points[slot],-1);
                }
            }
            return new LocalPages(files);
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
            OnlineFont font=book.online==null?null:OnlineFont.prepare(host,doc,key.style);
            ArrayList<Part> parts=new ArrayList<>();
            int pages=0;
            for(int at=from;;) {
                check();
                boolean vertical=RichPage.vertical(p,doc,at) && !doc.optBoolean("fixed");
                if(vertical && !estimate && book.online==null) {
                    // An exact, whole window needs no spans, image probes or
                    // StaticLayout. Partial TOC ranges still use the live layout.
                    RichPage.Bounds range=RichPage.bounds(p,section,at,doc);
                    columns.prepare(p,range,true,false);
                    Part known=columns.measured.get(at);
                    if(known!=null && (until<0 || known.end<=until)) {
                        parts.add(known);
                        pages+=known.pages;
                        at=known.end;
                        if(at>=p.body.length() || until>=0 && at>=until) break;
                        continue;
                    }
                }
                RichPage view=vertical?
                        columns.page(p,doc,at,titles.get(index),images,null,section,paths,!estimate):
                        new RichPage(p,doc,at,titles.get(index),key.width,key.height,inset,em,images,null,
                        section,paths,key.style);
                int count=measure(view,from,until,font);
                Part part=new Part(view.slice.raw(0),view.slice.rawEnd(view.slice.text.length()),count);
                parts.add(part);
                if(view.vertical) columns.counted(part,view,from,until);
                pages+=count;
                int next=view.slice.next>=0?view.slice.next:view.sectionEnd;
                if(next<0 || until>=0 && next>=until) break;
                if(next<=at) throw new IOException("无效分页位置");
                at=next;
            }
            return new Chapter(parts,pages,estimate);
        }

        private int measure(RichPage view,int from,int until,OnlineFont font) throws IOException {
            if(view.full) return 1;
            if(view.vertical && from<=view.slice.raw(0)
                    && (until<0 || until>=view.slice.rawEnd(view.slice.text.length()))) {
                Part part=columns.measured.get(view.slice.raw(0));
                if(part!=null && part.end==view.slice.next && part.end==view.slice.rawEnd(view.slice.text.length()))
                    return part.pages;
                return columns.fit(view).pages();
            }
            int width=view.vertical?room:Math.max(1,key.width-2*inset);
            String name=key.simplified?Lexicon.readerText(host,view.heading):view.heading;
            Layout h=name.isEmpty()?null:heading.layout(name,width,false);
            CharSequence display=view.displayedText(host,key.simplified);
            if(font!=null) {
                display=font.display(display);
                if(font.restyled() && !view.vertical)
                    ProseAlignment.spaceWebGlyphs((android.text.Spanned)display,body.paint,width,body.breaks,body.hyphens);
            }
            Layout text=body.layout(display,width,!view.vertical);
            return ReaderViewport.count(h,text,gap,view.vertical?Math.max(1,key.width-2*inset):room,view.slice,from,until);
        }
    }
}
