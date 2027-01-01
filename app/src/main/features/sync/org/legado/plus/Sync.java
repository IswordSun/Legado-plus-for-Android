// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;
import org.legado.plus.Books.Book;

/** Never wait for the server on the reader thread. Only one DAV exchange at a time. */
final class Sync {
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final AtomicBoolean queued=new AtomicBoolean();
    private static final AtomicBoolean sending=new AtomicBoolean();
    private static final ExecutorService FILES=Executors.newSingleThreadExecutor();
    private static final ExecutorService COVERS=Executors.newSingleThreadExecutor();
    private static final AtomicBoolean coverPending=new AtomicBoolean();
    private static CompletableFuture<String> thumbnails(Context c,DavAccount account,boolean manual) {
        if(!account.library || (!manual && !coverPending.compareAndSet(false,true)))
            return CompletableFuture.completedFuture("");
        return CompletableFuture.supplyAsync(()->{
            // Allow a trailing pass if a user changes a cover while its old version is uploading.
            if(!manual) coverPending.set(false);
            try {
                return new CoverSync(c,account.id,new Dav(account)).run();
            } catch(Exception unavailable) { return CoverSync.RETRY; }
        },COVERS);
    }
    static void previewReady(Context c,String account) {
        DavAccount current=DavAccount.get(c);
        if(current.auto && account.equals(current.id)) thumbnails(c,current,false);
    }
    private static boolean lastFailed;
    private static void originals(Context c,CloudShelf shelf,DavAccount account) {
        if(!account.auto || !account.library || !sending.compareAndSet(false,true)) return;
        FILES.execute(()->{
            try { shelf.publish(); }
            catch(Exception error) {
                if(account.id.equals(DavAccount.get(c).id))
                    DavAccount.prefs(c).edit().putString("status","阅读记录已同步，原书上传未完成 · "+failure(error)).apply();
            } finally { sending.set(false); }
        });
    }
    private static final Handler main=new Handler(Looper.getMainLooper());
    private static String reading="";
    private static final java.util.Set<String> cold=new java.util.HashSet<>();
    private static boolean started;
    private static volatile long delay=300000;
    static long nextDelay() { return delay; }
    static synchronized void start(Books books) {
        if(started) return;
        started=true;
        for(Book b:books.list()) if(b.temporary) cold.add(b.id);
    }
    static synchronized boolean canExpire(Book b) {
        return !active(b.id) && cold.remove(b.id);
    }
    static void probe(Context context,String url,String user,String secret,boolean allowHttp,Done done) {
        Context app=context.getApplicationContext();
        IO.execute(()->{
            try {
                Dav.probe(DavAccount.get(app),url,user,secret,allowHttp);
                android.util.Log.i("LegadoDAV","probe ok");
                main.post(()->done.complete(null,"WebDAV 连接正常，未更改云端内容",true));
            } catch(Exception e) {
                diagnostic("probe",e);
                main.post(()->done.complete(null,failure(e),false));
            }
        });
    }
    static synchronized String readingId() { return reading; }
    static synchronized boolean active(String url) { return reading.equals(url); }
    static synchronized void release(String id) {
        if(active(id)) reading="";
    }
    static synchronized void reading(Context c,String id,boolean visible) {
        if(visible) { reading=id; cold.remove(id); }
        else {
            release(id);
            request(c);
        }
    }
    static synchronized void saved(Context c,Book book,int chapter,int offset,boolean finished) {
        if(!book.kindle) return;
        SharedPreferences p=CloudShelf.journal(c,DavAccount.get(c).id);
        SharedPreferences.Editor update=p.edit();
        stage(p,update,book,chapter,offset,finished);
        update.apply();
    }
    static void stage(SharedPreferences p,SharedPreferences.Editor update,Book book,int chapter,int offset,boolean finished) {
        stage(p,update,book,chapter,offset,finished,false);
    }
    static void stage(SharedPreferences p,SharedPreferences.Editor update,Book book,int chapter,int offset,
            boolean finished,boolean restored) {
        String id=CloudShelf.id(book.id);
        try {
            String seen=p.getString("seen:"+id,null);
            JSONArray base=new JSONArray();
            if(seen!=null) base.put(seen);
            JSONObject dirty=new JSONObject().put("chapter",chapter).put("offset",offset)
                    .put("finished",finished).put("base",base);
            if(restored) dirty.put("restored",true);
            if(book.online!=null) dirty.put("chapterUrl",book.online.loadedLink(chapter));
            update.putString("dirty:"+id,dirty.toString());
        } catch(JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    static void resolve(Context c,ProgressChoice draft,String revision,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            DavAccount account=DavAccount.get(app);
            try {
                draft.check(app);
                if(!draft.selectable(revision)) throw new Dav.Problem("该位置无法定位，请刷新目录后重试");
                new CloudShelf(app,account,new Dav(account)).choose(draft,revision);
                DavAccount.prefs(app).edit().putString("status","已保存阅读进度").apply();
                main.post(()->done.complete(null,"已保存阅读进度",true));
            } catch(Exception e) {
                diagnostic("choose",e);
                main.post(()->done.complete(null,failure(e),false));
            } finally {
                DavAccount.prefs(app).edit().putLong("refresh",android.os.SystemClock.elapsedRealtimeNanos()).apply();
            }
        });
    }

    static void request(Context context) {
        Context c=context.getApplicationContext();
        DavAccount a=DavAccount.get(c);
        if(a.id.isEmpty() || !a.auto || a.httpBlocked() ||
                (!a.hasContent() && !new BookDeletion(c,a.id).hasPending()) ||
                !queued.compareAndSet(false,true)) return;
        IO.execute(()->{
            queued.set(false);
            DavAccount current=DavAccount.get(c);
            if(current.auto && !current.httpBlocked() && current.id.equals(a.id)) run(c,null);
        });
    }
    interface Done { void complete(Book downloaded,String status,boolean success); }
    interface Opened {
        void ready(Book book,String status,CompletableFuture<Void> annotations);
    }
    static void open(Context c,Book book,Opened done) {
        synchronized(Sync.class) { cold.remove(book.id); }
        Context app=c.getApplicationContext();
        DavAccount account=DavAccount.get(c);
        // A confirmed offline return has already resolved the cached page. Do
        // not make it wait behind a DAV job or a foreground annotation GET.
        // The reader validates cached online positions in CloudShelf.pending.
        if(!book.cloud && (!book.kindle || !account.auto || account.id.isEmpty()
                || !account.library && !account.annotations
                || ResumeTrail.pendingReturn(c,account,book))) {
            done.ready(book,"",CompletableFuture.completedFuture(null));
            return;
        }
        CompletableFuture<Void> notes=new CompletableFuture<>();
        AtomicBoolean delivered=new AtomicBoolean();
        boolean needsPosition=account.library && !CloudShelf.journal(app,account.id)
                .contains("dirty:"+CloudShelf.id(book.id));
        Runnable fallback=()->{
            if(delivered.compareAndSet(false,true)) done.ready(book,
                    book.online!=null && needsPosition?"云端响应较慢，先用上次保存的进度":"",notes);
        };
        if(!book.cloud) {
            if(needsPosition) main.postDelayed(fallback,1200);
            else fallback.run();
        }
        IO.execute(()->{
            Book copy=book;
            String message="";
            Dav dav=null;
            try {
                if(!account.id.equals(DavAccount.get(app).id)) throw new Dav.Problem("同步账号已更改");
                dav=new Dav(account);
                if(book.cloud || !delivered.get()) {
                    CloudShelf shelf=new CloudShelf(app,account,dav);
                    if(book.cloud) {
                        copy=book.id.startsWith("cloud://") ? shelf.fetchOnline(book) : dav.fetch(new Books(app),book);
                        CloudShelf.journal(app,account.id).edit().remove("seen:"+CloudShelf.id(book.id)).apply();
                    }
                    shelf.resume(copy,book.cloud);
                }
            } catch(Exception e) { message=failure(e); }
            Book ready=copy;
            String status=message;
            main.post(()->{
                main.removeCallbacks(fallback);
                if(delivered.compareAndSet(false,true))
                    done.ready(ready.cloud ? null : ready,status,notes);
            });
            // Keep DAV requests serialized. Changes are observed in-place by
            // BookActivity even when the user has already turned the page.
            try {
                if(!ready.cloud && dav!=null && account.auto && account.annotations) {
                    JSONObject marks=dav.read("annotations_v1");
                    if(marks!=null) Marks.merge(app,account.id,marks);
                }
                notes.complete(null);
            } catch(Exception failure) {
                diagnostic("opening annotations",failure);
                notes.completeExceptionally(failure);
            }
        });
    }
    static void deleteBook(Context c,String account,Book book,Set<String> urls,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            boolean cloud=!account.isEmpty() && (book.kindle || book.cloud);
            boolean local=false;
            try {
                BookDeletion erase=new BookDeletion(app,account);
                synchronized(CloudShelf.PUBLISH_LOCK) {
                    erase.confirm(book,urls);
                    local=true;
                    if(cloud) erase.sync(new Dav(DavAccount.get(app)));
                }
                main.post(()->done.complete(null,cloud?"已从本机和云端删除":"已从本机删除",true));
            } catch(Exception e) {
                diagnostic("delete book",e);
                String status=local?"本机已删除，云端清理待重试 · "+failure(e):failure(e);
                if(local && account.equals(DavAccount.get(app).id))
                    DavAccount.prefs(app).edit().putString("status",status).apply();
                main.post(()->done.complete(null,status,false));
            }
        });
    }
    static void now(Context c,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->run(app,done));
    }
    static void configure(Context c,String url,String user,String secret,boolean allowHttp,boolean auto,boolean library,boolean annotations,boolean stats,boolean groups,boolean sources,
                          boolean fonts,boolean dictionaries,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            try {
                boolean first=DavAccount.get(app).id.isEmpty();
                DavAccount.save(app,url,user,secret,allowHttp,auto,library,annotations,stats,groups,sources,fonts,dictionaries);
                if(first) adoptOffline(app);
            } catch(Exception e) {
                diagnostic("configure",e);
                main.post(()->done.complete(null,e instanceof DavEndpoint.Invalid ? failure(e) :
                    e instanceof IllegalArgumentException ? "请检查账号，首次连接或更改地址、账号后需要输入密码":
                    "无法保存密码，请检查设备密钥库",false));
                return;
            }
            run(app,done);
        });
    }
    // Reading before the first account setup must not silently lose to an existing remote position.
    static synchronized void adoptOffline(Context c) {
        SharedPreferences old=CloudShelf.journal(c,"");
        SharedPreferences p=CloudShelf.journal(c,DavAccount.get(c).id);
        SharedPreferences.Editor dst=p.edit();
        for(String key:old.getAll().keySet()) {
            if(p.contains(key)) continue;
            if(key.startsWith(EditionSync.REV)) dst.putLong(key,old.getLong(key,1));
            else if(key.startsWith("dirty:") || key.startsWith("edition:") || key.startsWith("chosen:"))
                dst.putString(key,old.getString(key,null));
        }
        dst.apply();
        old.edit().clear().apply();
    }
    static void disconnect(Context c,Runnable done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            DavAccount.clear(app);
            main.post(done);
        });
    }

    private static void run(Context c,Done done) {
        CompletableFuture<String> covers=CompletableFuture.completedFuture("");
        DavAccount account=DavAccount.get(c);
        BookDeletion deletions=new BookDeletion(c,account.id);
        if(!account.id.isEmpty() && !account.hasContent() && !deletions.hasPending()) {
            String saved="设置已保存，当前未选择同步内容";
            if(done!=null) {
                DavAccount.prefs(c).edit().putString("status",saved).apply();
                main.post(()->done.complete(null,saved,true));
            }
            return;
        }
        CompletableFuture<String> resources=ResourceSync.sync(c,account,done!=null);
        String message;
        boolean ok=false;
        try {
            if(account.id.isEmpty()) throw new Dav.Problem("请先设置 WebDAV");
            Dav dav=new Dav(account);

            // Apply permanent deletions before snapshotting any shelf or marks.
            if(account.library || account.annotations || deletions.hasPending())
                deletions.sync(dav);
            CloudShelf shelf=new CloudShelf(c,account,dav);
            // Statistics have their own ETag and do not depend on the library,
            // annotations or an original file transfer succeeding.
            Exception shelfError=null;
            String statsError=null,groupError=null;
            try { if(account.library || account.annotations) shelf.exchange(); }
            catch(Exception e) { shelfError=e; }
            int sourceConflicts=0;
            if(account.groups || account.sources) try {
                sourceConflicts=ShelfGroups.exchange(c,account,dav);
            } catch(Exception e) {
                String detail=e instanceof JSONException?"云端文件格式不兼容，已保留原记录":
                        e instanceof IllegalArgumentException?"请检查分组数量和名称":failure(e);
                String domain=account.sources?(account.groups?"书架分组和书源":"书源规则"):"书架分组";
                groupError=domain+"未同步 · "+detail;
            }
            if(account.stats) try {
                ReadingStats.exchange(c,account,dav);
            } catch(Exception error) {
                String problem=error instanceof Dav.Problem ? error.getMessage() :
                        error instanceof JSONException ? "统计文件格式不兼容，已保留原记录" : failure(error);
                statsError="阅读统计未同步 · "+problem;
            }
            if(shelfError!=null) throw shelfError;
            // Bind offline images only after an enabled domain has confirmed this account.
            boolean connected=account.library || account.annotations ||
                    ((account.groups || account.sources) && groupError==null) || (account.stats && statsError==null);
            if(connected) try {
                CloudCovers.adoptOffline(c);
                covers=thumbnails(c,account,done!=null);
            } catch(java.io.IOException unavailable) {
                covers=CompletableFuture.completedFuture(CoverSync.RETRY);
            }
            if(done==null) originals(c,shelf,account);
            else try { shelf.publish(); } catch(Exception e) {
                throw new Dav.Problem((statsError==null?"阅读记录已同步":"阅读统计未同步")+"，原书上传未完成 · "+failure(e));
            }
            if(groupError!=null) throw new Dav.Problem(groupError+(statsError==null?"":"；"+statsError));
            if(statsError!=null) throw new Dav.Problem(statsError);
            message="已同步 · "+DateFormat.format("MM-dd HH:mm",System.currentTimeMillis());
            if(sourceConflicts>0) message+=" · "+sourceConflicts+" 个书源有冲突，已保留云端规则";
            if(shelf.editionsFailed) message+=" · 换源记录未同步，已保留本机选择";
            if(shelf.unresolved>0) message+=" · "+shelf.unresolved+" 本进度待选择";
            if(shelf.unlocated>0) message+=" · "+shelf.unlocated+" 本无法定位，已保留原进度";
            ok=true;
        } catch(Exception e) {
            diagnostic(done==null?"auto":"sync",e);
            message=failure(e);
        }
        delay=ok ? 300000 : lastFailed ? Math.min(delay*2,300000) : 30000;
        lastFailed=!ok;
        if(!account.id.isEmpty()) DavAccount.prefs(c).edit().putString("status",message)
                .putLong("refresh",android.os.SystemClock.elapsedRealtimeNanos()).apply();
        String status=message;
        boolean success=ok;
        // Background file transfers do not hold up opening a book or saving progress.
        CompletableFuture<String> thumbnails=done==null?CompletableFuture.completedFuture(""):covers;
        thumbnails.thenAccept(summary->resources.thenAccept(problem->{
            String base=success && !problem.isEmpty()?"部分同步未完成":status;
            String result=base+(success && !summary.isEmpty()?" · "+summary:"")+
                    (problem.isEmpty()?"":" · "+problem);
            if(!result.equals(status) && account.id.equals(DavAccount.get(c).id) &&
                    status.equals(DavAccount.prefs(c).getString("status","")))
                DavAccount.prefs(c).edit().putString("status",result).apply();
            if(done!=null) main.post(()->done.complete(null,result,success && problem.isEmpty()));
        }));
    }
    // Never log exception messages or a URI. Both can contain account data.
    private static void diagnostic(String stage,Exception e) {
        String reason=e instanceof DavEndpoint.Invalid bad?bad.reason:e.getClass().getSimpleName();
        android.util.Log.w("LegadoDAV",stage+" failed reason="+reason);
    }
    static String failure(Exception e) {
        if(e instanceof DavEndpoint.Invalid) return e.getMessage();
        if(e instanceof java.net.UnknownHostException) return "无法解析 WebDAV 域名，请检查域名和网络";
        if(e instanceof java.net.SocketTimeoutException) return "WebDAV 连接或响应超时，请检查网络和端口";
        if(e instanceof java.net.ConnectException || e instanceof java.net.NoRouteToHostException)
            return "无法连接 WebDAV 服务器，请检查网络、地址和端口";
        if(e instanceof Dav.Problem || e instanceof Online.Problem || e instanceof Publication.Problem) return e.getMessage();
        if(e instanceof JSONException) return "同步文件格式不兼容，已保留本机数据";
        if(e instanceof javax.net.ssl.SSLException) return "无法验证 WebDAV 安全连接";
        if(e instanceof java.security.GeneralSecurityException) return "设备密钥不可用，请重新填写密码";
        return "未完成同步，请检查网络和 WebDAV 地址后重试";
    }
}
