// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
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
    private static void thumbnails(Context c,Dav dav,DavAccount account) {
        if(!account.library || !coverPending.compareAndSet(false,true)) return;
        COVERS.execute(()->{
            try {
                if(account.id.equals(DavAccount.get(c).id)) CloudCovers.refresh(c,account.id,dav);
            } catch(Exception unavailable) {
                // Cover failures do not invalidate the reading data. Retry on the next exchange.
            } finally { coverPending.set(false); }
        });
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
    static void probe(Context context,String url,String user,String secret,Done done) {
        Context app=context.getApplicationContext();
        IO.execute(()->{
            try {
                Dav.probe(DavAccount.get(app),url,user,secret);
                main.post(()->done.complete(null,"WebDAV 连接正常，未更改云端内容",true));
            } catch(Exception e) {
                main.post(()->done.complete(null,e instanceof IllegalArgumentException?
                    "请检查服务器地址，公网地址需使用 HTTPS":failure(e),false));
            }
        });
    }
    static synchronized boolean active(String url) { return reading.equals(url); }
    static synchronized void reading(Context c,String id,boolean visible) {
        if(visible) { reading=id; cold.remove(id); }
        else {
            if(active(id)) reading="";
            request(c);
        }
    }
    static synchronized void saved(Context c,Book book,int chapter,int offset,boolean finished) {
        if(!book.kindle) return;
        String id=Wire.bindingId(book.id);
        SharedPreferences p=CloudShelf.journal(c,DavAccount.get(c).id);
        try {
            String seen=p.getString("seen:"+id,null);
            JSONArray base=new JSONArray();
            if(seen!=null) base.put(seen);
            JSONObject dirty=new JSONObject().put("chapter",chapter).put("offset",offset)
                    .put("finished",finished).put("base",base);
            p.edit().putString("dirty:"+id,dirty.toString()).apply();
        } catch(JSONException impossible) { throw new IllegalStateException(impossible); }
    }
    static void resolve(Context c,String id,JSONObject positions,String selected) throws JSONException {
        JSONObject dirty=new JSONObject().put("base",positions.names()).put("choice",positions.getJSONObject(selected));
        CloudShelf.journal(c,DavAccount.get(c).id).edit().putString("dirty:"+id,dirty.toString()).apply();
    }

    static void request(Context context) {
        Context c=context.getApplicationContext();
        DavAccount a=DavAccount.get(c);
        if(a.id.isEmpty() || !a.auto || !queued.compareAndSet(false,true)) return;
        IO.execute(()->{
            queued.set(false);
            DavAccount current=DavAccount.get(c);
            if(current.auto && current.id.equals(a.id)) run(c,null);
        });
    }
    interface Done { void complete(Book downloaded,String status,boolean success); }
    static void open(Context c,Book book,Done done) {
        synchronized(Sync.class) { cold.remove(book.id); }
        Context app=c.getApplicationContext();
        DavAccount account=DavAccount.get(c);
        if(!book.cloud && (!book.kindle || !account.auto || account.id.isEmpty())) {
            done.complete(book,"",true);
            return;
        }
        AtomicBoolean delivered=new AtomicBoolean();
        if(!book.cloud) main.postDelayed(()->{
            if(delivered.compareAndSet(false,true)) done.complete(book,"",true);
        },1200);
        IO.execute(()->{
            if(delivered.get()) return;
            Book copy=book;
            String message="";
            try {
                if(!account.id.equals(DavAccount.get(app).id)) throw new Dav.Problem("同步账号已更改");
                Dav dav=new Dav(account);
                if(book.cloud) {
                    copy=dav.fetch(new Books(app),book);
                    CloudShelf.journal(app,account.id).edit().remove("seen:"+Wire.bindingId(book.id)).apply();
                }
                if(account.auto) new CloudShelf(app,account,dav).resume(copy);
            } catch(Exception e) { message=failure(e); }
            Book ready=copy;
            String status=message;
            main.post(()->{
                if(delivered.compareAndSet(false,true))
                    done.complete(ready.cloud ? null : ready,status,!ready.cloud);
            });
        });
    }
    static void now(Context c,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->run(app,done));
    }
    static void configure(Context c,String url,String user,String secret,boolean auto,boolean library,boolean annotations,Done done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            try {
                boolean first=DavAccount.get(app).id.isEmpty();
                DavAccount.save(app,url,user,secret,auto,library,annotations);
                if(first) adoptOffline(app);
            } catch(Exception e) {
                main.post(()->done.complete(null,e instanceof IllegalArgumentException ?
                    "请检查地址和账号，首次连接或更改账号需要输入密码":"无法保存密码，请检查设备密钥库",false));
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
        for(String key:old.getAll().keySet()) if(key.startsWith("dirty:") && !p.contains(key))
            dst.putString(key,old.getString(key,null));
        dst.apply();
        old.edit().clear().apply();
    }
    static void disconnect(Context c,Runnable done) {
        Context app=c.getApplicationContext();
        IO.execute(()->{
            DavAccount.prefs(app).edit().clear().apply();
            main.post(done);
        });
    }

    private static void run(Context c,Done done) {
        DavAccount account=DavAccount.get(c);
        String message;
        boolean ok=false;
        try {
            if(account.id.isEmpty()) throw new Dav.Problem("请先设置 WebDAV");
            Dav dav=new Dav(account);

            CloudShelf shelf=new CloudShelf(c,account,dav);
            shelf.exchange();
            thumbnails(c,dav,account);
            if(done==null) originals(c,shelf,account);
            else try { shelf.publish(); } catch(Exception e) {
                throw new Dav.Problem("阅读记录已同步，原书上传未完成 · "+failure(e));
            }
            message="已同步 · "+DateFormat.format("MM-dd HH:mm",System.currentTimeMillis());
            if(shelf.unresolved>0) message+=" · "+shelf.unresolved+" 本进度待选择";
            if(shelf.unlocated>0) message+=" · "+shelf.unlocated+" 本无法定位，已保留原进度";
            ok=true;
        } catch(Exception e) { message=failure(e); }
        delay=ok ? 300000 : lastFailed ? Math.min(delay*2,300000) : 30000;
        lastFailed=!ok;
        if(!account.id.isEmpty()) DavAccount.prefs(c).edit().putString("status",message)
                .putLong("refresh",android.os.SystemClock.elapsedRealtimeNanos()).apply();
        if(done!=null) {
            String status=message;
            boolean success=ok;
            main.post(()->done.complete(null,status,success));
        }
    }
    static String failure(Exception e) {
        if(e instanceof Dav.Problem || e instanceof Publication.Problem) return e.getMessage();
        if(e instanceof JSONException) return "同步文件格式不兼容，已保留本机数据";
        if(e instanceof javax.net.ssl.SSLException) return "无法验证 WebDAV 安全连接";
        if(e instanceof java.security.GeneralSecurityException) return "设备密钥不可用，请重新填写密码";
        return "未完成同步，请检查网络和 WebDAV 地址后重试";
    }
}
