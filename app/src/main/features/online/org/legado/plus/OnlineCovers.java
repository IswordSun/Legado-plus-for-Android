// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.*;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import org.legado.plus.Books.Book;

/** Only a visible result or an explicit add requests site art. Sync reads local PNGs only. */
final class OnlineCovers {
    private static final long LIMIT=32L*1024*1024;
    private static final ThreadPoolExecutor NETWORK=new ThreadPoolExecutor(3,3,30,TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    private static final ExecutorService DISK=Executors.newSingleThreadExecutor();
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final Map<String,Job> ACTIVE=new HashMap<>();
    private static final ArrayDeque<Job> WAITING=new ArrayDeque<>();
    private static int running;
    // Disk thread only. Recount on the first write and when near the limit.
    private static long diskBytes=-1;
    private static int diskFiles;
    private static final LruCache<String,Long> RETRY=new LruCache<>(128);
    private static final CoverCache MEMORY=new CoverCache();
    static { NETWORK.allowCoreThreadTimeOut(true); }

    private final Context app;
    private final String account,source,site,version,primary,fallback,bookUrl,title,placeholder;
    private final File directory;

    private OnlineCovers(Context c,String account,String source,String site,String version,String primary,String fallback,
                         String bookUrl,String title,String placeholder) {
        this.bookUrl=bookUrl;
        this.title=title;
        this.placeholder=placeholder;
        this.app=c.getApplicationContext();
        this.account=account;
        this.source=source;
        this.site=site;
        this.version=version;
        this.primary=primary;
        this.fallback=fallback;
        directory=new File(app.getCacheDir(),"online-covers");
    }
    private OnlineCovers(Context c,String account,OnlineBook b) {
        this(c,account,b.source,b.sourceUrl,b.coverVersion,b.coverUrl,b.coverFallback,b.bookUrl,b.title,b.coverPlaceholder);
    }

    static void bind(ImageView image,JSONObject row) {
        Context c=image.getContext();
        Context app=c.getApplicationContext();
        String account=DavAccount.get(app).id;
        DISK.execute(()->new OnlineCovers(app,account,row.optString("source"),row.optString("sourceUrl"),
                row.optString("coverVersion"),row.optString("coverUrl"),row.optString("coverFallback"),
                row.optString("bookUrl"),row.optString("name"),row.optString("coverPlaceholder"))
                .display(image,null));
    }

    static void bind(ImageView image,String account,Book book) {
        if(!book.online.coverUrl.isEmpty())
            new OnlineCovers(image.getContext(),account,book.online).display(image,book);
    }

    private void display(ImageView image,Book book) {
        WeakReference<ImageView> target=new WeakReference<>(image);
        load(target).thenAccept(bitmap->{
            ImageView view=target.get();
            if(bitmap!=null && view!=null) CloudCovers.show(view,account,bitmap,book);
        });
    }

    static void prefetch(Context app,Book book) {
        if(book.online.coverUrl.isEmpty()) return;
        String account=DavAccount.get(app).id;
        OnlineCovers covers=new OnlineCovers(app,account,book.online);
        covers.load(null);
    }

    // Older imports stored the site's shared loading indicator as a cover.
    // Never reuse that bitmap or collapse different books into a single job.
    private static boolean loadingImage(String url) {
        return url.endsWith("/novel-static/5cb03bd354145bc7815a5e09d4b15cfc");
    }
    private static String key(String account,String source,String site,String version,String url,String book) {
        if(loadingImage(url)) url+="\n"+book;
        return Wire.digest(account+"\n"+source+"\n"+site+"\n"+version+"\n"+url)+".png";
    }
    static Bitmap peek(String account,OnlineBook book,String url) {
        return url.isEmpty()?null:MEMORY.get(key(account,book.source,book.sourceUrl,book.coverVersion,url,book.bookUrl));
    }
    private File file(String url) {
        return new File(directory,key(account,source,site,version,url,bookUrl));
    }

    static File readyFile(Context c,String account,OnlineBook b) {
        if(b.coverUrl.isEmpty()) return null;
        OnlineCovers covers=new OnlineCovers(c,account,b);
        File path=covers.file(b.coverUrl);
        if(path.isFile()) return path;
        if(b.coverFallback.isEmpty()) return null;
        path=covers.file(b.coverFallback);
        return path.isFile()?path:null;
    }

    private CompletableFuture<Bitmap> load(WeakReference<ImageView> target) {
        return request(primary,target).thenCompose(first->first!=null || fallback.isEmpty()
                ? CompletableFuture.completedFuture(first) : request(fallback,target));
    }

    // Tasks enter the network pool only when a slot is free. An off-screen
    // result cannot occupy a slot or cause a newly visible row to be dropped.
    private final class Job {
        final String url,key;
        final File path;
        final CompletableFuture<Bitmap> result=new CompletableFuture<>();
        final List<WeakReference<ImageView>> targets=new ArrayList<>();
        boolean keep;
        Job(String url,File path) {
            this.url=url;
            this.path=path;
            key=path.getName();
        }
        void checkDisk() {
            Bitmap bitmap=read(path);
            Long retry=RETRY.get(key);
            if(bitmap!=null || retry!=null && retry>SystemClock.elapsedRealtime()) {
                finish(bitmap,false);
                return;
            }
            MAIN.post(()->{
                WAITING.add(this);
                pump();
            });
        }
        boolean wanted() {
            synchronized(ACTIVE) {
                if(keep) return true;
                for(WeakReference<ImageView> ref:targets) {
                    ImageView view=ref.get();
                    if(view!=null && view.isAttachedToWindow()) return true;
                }
                ACTIVE.remove(key);
            }
            result.cancel(false);
            return false;
        }
        void run() {
            try { finish(download(url,path),true); }
            finally { MAIN.post(()->{ running--; pump(); }); }
        }
        void finish(Bitmap bitmap,boolean fetched) {
            if(bitmap!=null) MEMORY.put(key,bitmap);
            synchronized(ACTIVE) { ACTIVE.remove(key); }
            result.complete(bitmap);
            if(fetched && bitmap!=null && (keep || loadingImage(url))) Sync.previewReady(app,account);
        }
    }

    private static void pump() {
        while(running<3 && !WAITING.isEmpty()) {
            Job job=WAITING.removeFirst();
            if(!job.wanted()) continue;
            running++;
            NETWORK.execute(job::run);
        }
        if(WAITING.size()>24) WAITING.removeIf(job->!job.wanted());
    }

    private CompletableFuture<Bitmap> request(String url,WeakReference<ImageView> target) {
        File path=file(url);
        String key=path.getName();
        synchronized(ACTIVE) {
            Bitmap hit=MEMORY.get(key);
            if(hit!=null && (target!=null || path.isFile())) return CompletableFuture.completedFuture(hit);
            Job job=ACTIVE.get(key);
            if(job==null) {
                job=new Job(url,path);
                ACTIVE.put(key,job);
                DISK.execute(job::checkDisk);
            }
            if(target==null) job.keep=true;
            else job.targets.add(target);
            return job.result;
        }
    }

    private static Bitmap read(File path) {
        if(!path.isFile()) return null;
        try {
            if(path.length()<=3*CloudCovers.MAX) {
                BitmapFactory.Options opts=new BitmapFactory.Options();
                opts.inJustDecodeBounds=true;
                BitmapFactory.decodeFile(path.getPath(),opts);
                if(opts.outWidth>=2 && opts.outWidth<=360 && opts.outHeight>=2 && opts.outHeight<=540
                        && "image/png".equals(opts.outMimeType)) {
                    opts.inJustDecodeBounds=false;
                    Bitmap bitmap=BitmapFactory.decodeFile(path.getPath(),opts);
                    if(bitmap!=null) {
                        path.setLastModified(System.currentTimeMillis());
                        return bitmap;
                    }
                }
            }
        } catch(RuntimeException invalid) { /* Rebuild invalid cache entries. */ }
        catch(OutOfMemoryError low) { return null; }
        path.delete();
        return null;
    }

    private SourceRule active() throws IOException {
        SourceRule rule=Sources.load(app).rules.get(site);
        return rule!=null && rule.item.enabled && rule.binding().equals(source) && !version.isEmpty() && rule.coverVersion().equals(version)
                && account.equals(DavAccount.get(app).id)?rule:null;
    }

    // An expired cover for a public edition can only be refreshed from
    // its canonical detail page. Its import key can name a different host.
    private void refreshPublic(SourceRule rule,File tmp) throws Exception {
        if(!OnlineRequest.publicPage(bookUrl)) throw new IOException("封面来源无效");
        String raw=rule.readingJson(app);
        OnlineRequest page=OnlineRequest.get(app,new JSONObject(raw),rule,bookUrl,"",1);
        JSONObject detail=OnlineParser.parse(app,"info",raw,page.url,page.body);
        String fresh=OnlineRequest.coverUrl(page.url,detail.optString("coverUrl"));
        if(fresh.isEmpty() || fresh.equals(primary) || loadingImage(fresh) ||
                !title.equals(detail.optString("name")) || active()!=rule) throw new IOException("暂无新封面");
        OnlineRequest.downloadCover(app,new JSONObject(),fresh,tmp);
    }

    private void refresh(String selected,File tmp) throws Exception {
        OnlineRequest page=OnlineRequest.publicCoverPage(app,site,bookUrl);
        String expected=new JSONObject().put("name",title).put("coverUrl",selected).toString();
        String found=OnlineParser.parse(app,"pageCover",expected,page.url,page.body).optString("coverUrl");
        String fresh=OnlineRequest.coverUrl(page.url,found);
        if(fresh.isEmpty() || loadingImage(fresh) || active()==null) throw new IOException("封面尚不可用");
        OnlineRequest.downloadCover(app,new JSONObject(),fresh,tmp);
    }

    private Bitmap download(String url,File path) {
        File tmp=null;
        try {
            SourceRule rule=active();
            if(rule==null) return null;
            if(!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) return null;
            tmp=File.createTempFile("original-",".part",directory);
            if(loadingImage(url)) refresh(url,tmp);
            else try { OnlineRequest.downloadCover(app,rule.coverOptions(),url,tmp); }
            catch(IOException unavailable) {
                if(unavailable instanceof InterruptedIOException || !url.equals(primary)) throw unavailable;
                if(rule.publicReading) {
                    if(OnlineRequest.retrySeconds(app,url)>0) throw unavailable;
                    refreshPublic(rule,tmp);
                } else if(!placeholder.isEmpty()) refresh(placeholder,tmp);
                else throw unavailable;
            }
            byte[] bytes=CoverImage.color(tmp);
            try(FileOutputStream out=new FileOutputStream(tmp)) { out.write(bytes); }
            // A rule or account may have changed during a slow request.
            if(active()==null) return null;
            Files.move(tmp.toPath(),path.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            DISK.execute(()->trim(directory,bytes.length));
            return read(path);
        } catch(Exception | OutOfMemoryError unavailable) {
            RETRY.put(path.getName(),SystemClock.elapsedRealtime()+30000);
            return null;
        } finally { if(tmp!=null) tmp.delete(); }
    }

    private static void trim(File directory,long added) {
        if(diskBytes>=0 && (diskBytes+=added)<=LIMIT && ++diskFiles<=1024) return;
        File[] files=directory.listFiles();
        if(files==null) return;
        long cutoff=System.currentTimeMillis()-3600000;
        List<File> cached=new ArrayList<>();
        diskBytes=0;
        for(File f:files) {
            if(f.getName().endsWith(".png")) {
                cached.add(f);
                diskBytes+=f.length();
            } else if(f.lastModified()<cutoff) f.delete();
        }
        diskFiles=cached.size();
        if(diskBytes<=LIMIT && diskFiles<=1024) return;
        Map<File,Long> times=new HashMap<>();
        for(File f:cached) times.put(f,f.lastModified());
        cached.sort(Comparator.comparingLong(times::get));
        for(File f:cached) {
            long bytes=f.length();
            if(f.delete()) {
                MEMORY.remove(f.getName());
                diskFiles--;
                diskBytes-=bytes;
                if(diskBytes<=LIMIT*7/8 && diskFiles<=896) break;
            }
        }
    }
}
