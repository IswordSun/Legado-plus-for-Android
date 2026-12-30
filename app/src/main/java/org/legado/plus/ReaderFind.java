// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;
import org.legado.plus.Books.Book;

/** Only complete chapters are published. Pausing drops the uncommitted tail,
 * so a resume never double-counts a partially scanned chapter. */
final class ReaderFind {
    static final int MAX_HITS=8192, MAX_QUERY=128, BATCH=512;
    record Hit(int chapter,int start,int end,String document,String excerpt,int from,int to,String title) {}
    // Keep only the range between searches. Never pin a parsed spine in the scan.
    record Section(int chapter,int number,int start,int end,String document,ChapterStops.Span span) {
        static Section at(int chapter,TxtPosition page,ChapterStops stops,ChapterStops.Section parts,int offset) {
            int slot=parts.slot(offset),number=parts.number(slot),end=parts.next(slot);
            return new Section(chapter,number,slot==0?0:parts.points[slot],
                    end<0?page.body.length():end,page.document,stops.span(chapter,number));
        }
    }
    Section section;
    private record Gap(int start,int end) {}
    private static final class Batch {
        final List<Hit> hits=new ArrayList<>();
        long total;
        int scanned,missing,skipped,noText,extraSections;
    }
    private final Context app;
    private final String account;
    private final Books books;
    private final Book book;
    private final List<String> titles;
    private final ChapterStops stops;
    private final Handler main=new Handler(Looper.getMainLooper());
    private Thread worker;
    final List<Hit> hits=new ArrayList<>();
    final boolean online,pdf;
    final int chapters;
    String query="",error="";
    int scanned,missing,skipped,noText;
    private int extraSections;
    long total;
    boolean running,done;
    int selected=-1;
    // Kept with the in-memory scan, never with the book or sync metadata.
    // Results are append-only until start() replaces the query.
    record Viewport(int first,int offset,int width) {}
    Viewport viewport;
    boolean pausedForHit;
    record Origin(int chapter,int offset,String document,boolean completed) {}
    Origin origin;

    ReaderFind(Context context,Book book,List<String> titles,ChapterStops stops) {
        app=context.getApplicationContext();
        account=DavAccount.get(app).id;
        books=new Books(app);
        this.book=book;
        this.titles=titles;
        this.stops=stops;
        online=book.online!=null;
        pdf=book.pdf();
        chapters=book.linearCount;
    }

    boolean belongs(Context c,Book current) {
        return account.equals(DavAccount.get(c).id) && book.id.equals(current.id) && online==(current.online!=null) &&
                chapters==current.linearCount && (!online || current.online!=null &&
                current.online.catalog.equals(book.online.catalog));
    }

    int units() { return section==null?chapters:section.span.limit()-section.span.first(); }

    // A preview can jump between files without leaving the search scope.
    void relocate(Section here) {
        if(section.equals(here)) return;
        if(here!=null && section.chapter!=here.chapter && section.number==here.number &&
                section.span.equals(here.span)) section=here;
        else reset(here);
    }

    String coverage() {
        if(pdf) return scanned+" / "+chapters+" 页";
        // The parser resumes at a physical document. The exact number of TOC
        // sections is known only after resolving anchors in the last document.
        if(book.rich && !done) return (100L*scanned/Math.max(1,chapters))+"%";
        if(book.rich && stops!=null && stops.directoryCount()>0)
            return stops.directoryCount()+" / "+stops.directoryCount()+" 章";
        return (scanned+extraSections)+" / "+(chapters+extraSections)+" 章";
    }

    void reset(Section scope) {
        stop();
        section=scope;
        query=error="";
        hits.clear();
        selected=-1;
        viewport=null;
        total=scanned=missing=skipped=noText=extraSections=0;
        done=pausedForHit=false;
    }

    void start(String input,Runnable changed) {
        start(input,null,null,null,changed);
    }

    void start(String input,Section scope,TxtPosition page,JSONObject data,Runnable changed) {
        reset(scope);
        query=input.trim();
        resume(page,data,changed);
    }

    void stop() {
        if(worker!=null) worker.interrupt();
        worker=null;
        running=false;
    }

    void resume(Runnable changed) {
        resume(null,null,changed);
    }

    void resume(TxtPosition page,JSONObject data,Runnable changed) {
        if(running || done) return;
        if(query.isEmpty() || query.length()>MAX_QUERY) {
            error="请输入 1 到 128 个字符";
            changed.run();
            return;
        }
        running=true;
        error="";
        int begin=scanned,kept=hits.size();
        String text=query;
        Section scope=section;
        TxtPosition currentPage=scope==null?null:page;
        JSONObject currentData=scope==null?null:data;
        worker=new Thread(()->{
            Thread current=Thread.currentThread();
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try {
                Consumer<Batch> publish=batch->main.post(()->{
                    if(worker!=current) return;
                    merge(batch);
                    if(done) { running=false;worker=null; }
                    changed.run();
                });
                if(scope==null || scope.span.limit()-scope.span.first()>1)
                    collect(text,begin,kept,publish,scope,currentPage,currentData);
                else {
                    verify();
                    if(currentPage==null || !currentPage.document.equals(scope.document))
                        throw new IOException("正文已变化");
                    Batch batch=new Batch();
                    new Pattern(text).match(scope.chapter,currentPage,currentData,batch,MAX_HITS,
                            scope.start,scope.end,ChapterStops.Ranges.SINGLE);
                    check();
                    verify();
                    batch.scanned=1;
                    publish.accept(batch);
                }
            } catch(IOException | RuntimeException e) {
                main.post(()->{
                    if(worker!=current) return;
                    running=false;
                    worker=null;
                    error="查找中断，请检查本机书籍后继续";
                    changed.run();
                });
            }
        },"reader-find");
        worker.start();
        changed.run();
    }

    private void merge(Batch b) {
        scanned=b.scanned;
        missing+=b.missing;
        skipped+=b.skipped;
        noText+=b.noText;
        extraSections+=b.extraSections;
        total+=b.total;
        hits.addAll(b.hits);
        done=scanned==units();
    }

    private static void check() throws InterruptedIOException {
        if(Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
    void verify() throws IOException {
        if(!account.equals(DavAccount.get(app).id) ||
                book.kindle && !account.isEmpty() &&
                CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
            throw new IOException("书架或账号已更改");
        if(online) book.online.requireCurrent(app);
    }

    private void collect(String text,int start,int kept,Consumer<Batch> sink,
                         Section scope,TxtPosition current,JSONObject data) throws IOException {
        Pattern pattern=new Pattern(text);
        int first=scope==null?0:scope.span.first(),lastFile=scope==null?chapters:scope.span.limit();
        if(scope!=null && (current==null || !current.document.equals(scope.document)))
            throw new IOException("正文已变化");
        int i=first+start;
        while(i<lastFile) {
            verify();
            // Release the decoder's document store and renew its CPU budget regularly.
            int limit=Math.min(lastFile,i+(pdf?64:BATCH));
            Batch batch=new Batch();
            long last=SystemClock.uptimeMillis();
            try(Books.SearchSession session=book.rich?books.openSearch(book):null) {
                for(;i<limit;i++) {
                    check();
                    if(scope!=null && i==scope.chapter) {
                        pattern.match(i,current,data,batch,MAX_HITS-kept,scope.start,scope.end,ChapterStops.Ranges.SINGLE);
                    } else if(book.fixed(i) && !pdf) batch.skipped++;
                    else try {
                        JSONObject doc=online?books.cachedPage(book,i):session==null?null:session.page(i);
                        if(online && doc==null) batch.missing++;
                        else if(pdf && doc.optString("text").trim().isEmpty()) batch.noText++;
                        else {
                            String raw=doc==null?books.read(book,i):doc.optString("text",null);
                            if(raw==null) throw new IOException("无正文");
                            TxtPosition p=new TxtPosition(book.id,book.address(i),titles.get(i),raw,book.rich,false);
                            ChapterStops.Ranges parts=pdf?ChapterStops.Ranges.SINGLE:stops.ranges(i,p,doc);
                            if(scope!=null && stops.shared(i)) {
                                // Never include the preceding section if an anchor is unresolved.
                                int slot=0;
                                while(parts.numbers!=null && slot<parts.numbers.length &&
                                        parts.numbers[slot]!=scope.number) slot++;
                                if(parts.numbers==null || slot==parts.numbers.length) batch.skipped++;
                                else pattern.match(i,p,doc,batch,MAX_HITS-kept,parts.points[slot],
                                        parts.next(slot)<0?p.body.length():parts.next(slot),parts);
                            } else pattern.match(i,p,doc,batch,MAX_HITS-kept,0,p.body.length(),parts);
                            batch.extraSections+=parts.points.length-1;
                        }
                    } catch(InterruptedIOException interrupted) {
                        throw interrupted;
                    } catch(IOException unavailable) {
                        check();
                        if(session!=null && session.closed()) throw unavailable;
                        batch.skipped++;
                    }
                    long now=SystemClock.uptimeMillis();
                    if(i+1==limit || now-last>=120) {
                        check();
                        verify();
                        batch.scanned=i+1-first;
                        kept+=batch.hits.size();
                        sink.accept(batch);
                        batch=new Batch();
                        last=now;
                    }
                }
            }
        }
    }

    // Exclude replaced text and break matches at inserted illustrations.
    // Metadata is UTF-8; offsets returned to BookActivity are UTF-16 in body.
    private static List<Gap> gaps(TxtPosition p,JSONObject doc,ChapterStops.Ranges parts) {
        List<Gap> ranges=new ArrayList<>();
        if(doc==null) return ranges;
        for(String key:new String[]{"hidden","notes","images","illustrations"}) {
            JSONArray rows=doc.optJSONArray(key);
            boolean inserted=key.equals("illustrations");
            for(int i=0;rows!=null && i<rows.length();i++) {
                JSONObject row=rows.optJSONObject(i);
                if(row==null) continue;
                int a=p.offset(row.optInt(inserted?"offset":"start",-1));
                int b=inserted?a:p.offset(row.optInt("end",-1));
                if(a>=0 && (b>a || inserted)) ranges.add(new Gap(a,b));
            }
        }
        // Chapter breaks take no characters but delimit both matches and excerpts.
        for(int i=1;i<parts.points.length;i++) ranges.add(new Gap(parts.points[i],parts.points[i]));
        ranges.sort(Comparator.comparingInt(Gap::start));
        return ranges;
    }

    static boolean valid(Hit hit,TxtPosition p,JSONObject doc) {
        if(!hit.document.equals(p.document) || hit.start<0 || hit.end>p.body.length()) return false;
        for(Gap g:gaps(p,doc,ChapterStops.Ranges.SINGLE)) if(g.start<hit.end && g.end>hit.start) return false;
        return true;
    }

    /** Mirror the reader's overlapping matches and ASCII folding. Work on
     * UTF-16 units so supplementary characters preserve Android coordinates. */
    private static final class Pattern {
        private final char[] needle;
        private final int[] prefix;
        private static char fold(char c) { return c>='A' && c<='Z'?(char)(c+32):c; }
        private int advance(int k,char c) {
            while(k>0 && needle[k]!=c) k=prefix[k-1];
            return needle[k]==c?k+1:k;
        }
        Pattern(String query) {
            needle=query.toCharArray();
            prefix=new int[needle.length];
            for(int i=0;i<needle.length;i++) {
                needle[i]=fold(needle[i]);
                if(i>0) prefix[i]=advance(prefix[i-1],needle[i]);
            }
        }
        void match(int chapter,TxtPosition p,JSONObject doc,Batch b,int room,int begin,int end,
                   ChapterStops.Ranges parts)
                throws InterruptedIOException {
            for(Gap gap:gaps(p,doc,parts)) {
                if(gap.end<=begin) continue;
                if(gap.start>=end) break;
                segment(chapter,p,begin,gap.start,b,room,parts);
                begin=Math.max(begin,gap.end);
                if(begin>=end) return;
            }
            segment(chapter,p,begin,end,b,room,parts);
        }
        void segment(int chapter,TxtPosition p,int left,int right,Batch b,int room,ChapterStops.Ranges parts)
                throws InterruptedIOException {
            String raw=p.body;
            for(int i=left,k=0;i<right;i++) {
                if((i&4095)==0) check();
                k=advance(k,fold(raw.charAt(i)));
                if(k!=needle.length) continue;
                int start=i+1-k,end=i+1;
                k=prefix[k-1];
                if(p.bytes(start)<0 || p.bytes(end)<0) continue;
                b.total++;
                if(b.hits.size()>=room) continue;
                int a=Math.max(left,start-20),z=Math.min(right,end+32);
                if(a>left && Character.isLowSurrogate(raw.charAt(a))) a--;
                if(z<right && Character.isLowSurrogate(raw.charAt(z))) z++;
                // Bound context to this paragraph, without changing a match
                // that itself spans multiple lines. Never rescan the chapter.
                for(int j=start-1;j>=a;j--) {
                    char c=raw.charAt(j);
                    if(c=='\n' || c=='\r') {a=j+1;break;}
                }
                for(int j=end;j<z;j++) {
                    char c=raw.charAt(j);
                    if(c=='\n' || c=='\r') {z=j;break;}
                }
                String excerpt=raw.substring(a,z).replace('\n',' ').replace('\r',' ');
                b.hits.add(new Hit(chapter,start,end,p.document,excerpt,start-a,end-a,
                        parts.label(parts.slot(start),"")));
            }
        }
    }
}
