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
    record Hit(int chapter,int start,int end,String document,String excerpt,int from,int to) {}
    private record Gap(int start,int end) {}
    private static final class Batch {
        final List<Hit> hits=new ArrayList<>();
        long total;
        int scanned,missing,skipped;
    }
    private final Context app;
    private final String account;
    private final Books books;
    private final Book book;
    private final List<String> titles;
    private final Handler main=new Handler(Looper.getMainLooper());
    private Thread worker;
    final List<Hit> hits=new ArrayList<>();
    final boolean online;
    final int chapters;
    String query="",error="";
    int scanned,missing,skipped;
    long total;
    boolean running,done;
    int selected=-1;
    boolean pausedForHit;
    record Origin(int chapter,int offset,String document,boolean completed) {}
    Origin origin;

    ReaderFind(Context context,Book book,List<String> titles) {
        app=context.getApplicationContext();
        account=DavAccount.get(app).id;
        books=new Books(app);
        this.book=book;
        this.titles=titles;
        online=book.online!=null;
        chapters=book.linearCount;
    }

    boolean belongs(Context c,Book current) {
        return account.equals(DavAccount.get(c).id) && book.id.equals(current.id) && online==(current.online!=null) &&
                chapters==current.linearCount && (!online || current.online!=null &&
                current.online.catalog.equals(book.online.catalog));
    }

    void start(String input,Runnable changed) {
        stop();
        query=input.trim();
        hits.clear();
        selected=-1;
        total=scanned=missing=skipped=0;
        done=pausedForHit=false;
        resume(changed);
    }

    void stop() {
        if(worker!=null) worker.interrupt();
        worker=null;
        running=false;
    }

    void resume(Runnable changed) {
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
        worker=new Thread(()->{
            Thread current=Thread.currentThread();
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            try {
                collect(text,begin,kept,batch->main.post(()->{
                    if(worker!=current) return;
                    merge(batch);
                    if(done) { running=false;worker=null; }
                    changed.run();
                }));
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
        total+=b.total;
        hits.addAll(b.hits);
        done=scanned==chapters;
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

    static JSONObject cached(Context app,Book book,int index) throws IOException {
        String text=book.online.read(app,index,false);
        return text==null?null:book.online.metadata(app,index,text);
    }

    private void collect(String text,int start,int kept,Consumer<Batch> sink) throws IOException {
        Pattern pattern=new Pattern(text);
        int i=start;
        while(i<chapters) {
            verify();
            int limit=Math.min(chapters,i+BATCH);
            Batch batch=new Batch();
            long last=SystemClock.uptimeMillis();
            try(Books.SearchSession session=book.rich?books.openSearch(book):null) {
                for(;i<limit;i++) {
                    check();
                    if(book.fixed(i)) batch.skipped++;
                    else try {
                        JSONObject doc=online?cached(app,book,i):session==null?null:session.page(i);
                        if(online && doc==null) batch.missing++;
                        else {
                            String raw=doc==null?books.read(book,i):doc.optString("text",null);
                            if(raw==null) throw new IOException("无正文");
                            TxtPosition p=new TxtPosition(book.id,book.address(i),titles.get(i),raw,book.rich,false);
                            pattern.match(i,p,doc,batch,MAX_HITS-kept);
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
                        batch.scanned=i+1;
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
    private static List<Gap> gaps(TxtPosition p,JSONObject doc) {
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
        ranges.sort(Comparator.comparingInt(Gap::start));
        return ranges;
    }

    static boolean valid(Hit hit,TxtPosition p,JSONObject doc) {
        if(!hit.document.equals(p.document) || hit.start<0 || hit.end>p.body.length()) return false;
        for(Gap g:gaps(p,doc)) if(g.start<hit.end && g.end>hit.start) return false;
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
        void match(int chapter,TxtPosition p,JSONObject doc,Batch b,int room) throws InterruptedIOException {
            int begin=0;
            for(Gap gap:gaps(p,doc)) {
                segment(chapter,p,begin,gap.start,b,room);
                begin=Math.max(begin,gap.end);
            }
            segment(chapter,p,begin,p.body.length(),b,room);
        }
        void segment(int chapter,TxtPosition p,int left,int right,Batch b,int room) throws InterruptedIOException {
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
                b.hits.add(new Hit(chapter,start,end,p.document,excerpt,start-a,end-a));
            }
        }
    }
}
