// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.BitSet;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.json.JSONObject;
import org.legado.plus.Books.Book;

/** Inspect the local chapter files independently of download history. The
 * first batch starts at the reader's position, even for very long catalogues. */
final class OfflineCheck {
    private static final ExecutorService io=Executors.newSingleThreadExecutor(r->new Thread(r,"check-chapters"));
    private static final Handler main=new Handler(Looper.getMainLooper());

    static final class Status {
        final int current,checked,total,ready,continuous,missing,broken,unknown,missingImages,imageChapters,limited;
        final String error;
        final boolean complete;
        final String account,id,catalog;
        private final BitSet readable,damaged,art;

        private Status(Scan s,String error) {
            this.error=error;
            id=s.book.id;
            catalog=s.book.online.catalog;
            account=s.account;
            total=s.book.count;
            checked=s.checked;
            current=s.current;
            complete=checked==total && error.isEmpty();
            readable=(BitSet)s.readable.clone();
            damaged=(BitSet)s.damaged.clone();
            art=(BitSet)s.art.clone();
            ready=readable.cardinality();
            broken=damaged.cardinality();
            continuous=readable.nextClearBit(current)-current;
            missing=checked-ready-broken;
            unknown=s.unknown;
            imageChapters=s.imageChapters;
            missingImages=s.missingImages;
            limited=s.limited;
        }
        boolean currentFor(Context app,Book book) {
            if(!account.equals(DavAccount.get(app).id) || !id.equals(book.id) ||
                    !catalog.equals(book.online.catalog) || !account.isEmpty() &&
                    CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(id),false)) return false;
            try { book.online.requireCurrent(app); return true; }
            catch(IOException stale) { return false; }
        }
        boolean readable(int chapter) { return chapter>=0 && readable.get(chapter); }
        boolean damaged(int chapter) { return chapter>=0 && damaged.get(chapter); }
        boolean checked(int chapter) {
            return chapter>=0 && chapter<total && (chapter-current+total)%total<checked;
        }
        int nextReadable(int chapter) { return readable.nextSetBit(chapter); }
        BitSet artTargets() { return (BitSet)art.clone(); }
        boolean needsArt() { return !art.isEmpty(); }
        boolean needsText(int count) {
            int end=Math.min(total,current+count);
            return checked(end-1) && continuous<end-current;
        }
    }

    private static final class Scan {
        final Context app;
        final Book book;
        final int current;
        final String account;
        final BitSet readable=new BitSet(),damaged=new BitSet(),art=new BitSet();
        int checked,unknown,imageChapters,missingImages,limited;
        Scan(Context app,Book book,int current) {
            this.app=app;
            this.book=book;
            this.current=Math.max(0,Math.min(current,book.count-1));
            account=DavAccount.get(app).id;
        }
        void validate() throws IOException {
            if(!account.equals(DavAccount.get(app).id) || !account.isEmpty() &&
                    CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
                throw new Online.Problem("账号或书架已变动，请重新打开");
            book.online.requireCurrent(app);
        }
        void inspect(int i,boolean images) throws IOException {
            OnlineBook local=book.online;
            String value=local.read(app,i,false);
            if(value==null) {
                if(local.hasTextFile(i)) damaged.set(i);
            } else {
                readable.set(i);
                if(images) {
                    JSONObject doc=local.metadata(app,i,value);
                    if(doc.optBoolean("canRefresh")) {
                        unknown++;
                        art.set(i);
                    }
                    int before=missingImages;
                    for(OnlineArt.Image image:OnlineArt.inspect(app,local,doc,false)) {
                        if(!image.ready()) {
                            missingImages++;
                            if(image.limited()) limited++;
                            else art.set(i);
                        }
                    }
                    if(missingImages>before) imageChapters++;
                }
            }
            checked++;
        }
        Status run(boolean images,int limit,Consumer<Status> progress) throws InterruptedIOException {
            try {
                validate();
                book.online.checkCatalog();
                long last=SystemClock.elapsedRealtime();
                int end=Math.min(book.count,limit);
                while(checked<end) {
                    OnlineRequest.check();
                    inspect((current+checked)%book.count,images);
                    if(checked<end && (checked==10 || checked%100==0 || SystemClock.elapsedRealtime()-last>=180)) {
                        validate();
                        if(progress!=null) progress.accept(new Status(this,""));
                        last=SystemClock.elapsedRealtime();
                    }
                }
                validate();
                return new Status(this,"");
            } catch(InterruptedIOException cancelled) { throw cancelled; }
            catch(Online.Problem error) { return new Status(this,error.getMessage()); }
            catch(IOException | RuntimeException invalid) { return new Status(this,"本机缓存检查中断，请重试"); }
            catch(OutOfMemoryError low) { return new Status(this,"可用内存不足，请稍后重试"); }
        }
    }

    static Status scan(Context c,Book b,int current,boolean images,int limit) throws InterruptedIOException {
        return new Scan(c.getApplicationContext(),b,current).run(images,limit,null);
    }

    static Future<?> start(Context c,Book b,int current,boolean images,Consumer<Status> callback) {
        Scan scan=new Scan(c.getApplicationContext(),b,current);
        // Posted snapshots also honor cancellation after the worker finishes.
        AtomicBoolean closed=new AtomicBoolean();
        Consumer<Status> deliver=status->main.post(()->{ if(!closed.get()) callback.accept(status); });
        FutureTask<Void> job=new FutureTask<Void>(()->{
            try { deliver.accept(scan.run(images,b.count,deliver)); }
            catch(InterruptedIOException ignored) {}
            return null;
        }) {
            @Override public boolean cancel(boolean interrupt) {
                closed.set(true);
                return super.cancel(interrupt);
            }
        };
        io.execute(job);
        return job;
    }
}
