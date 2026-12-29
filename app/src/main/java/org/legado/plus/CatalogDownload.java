// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.Locale;
import java.util.function.BiConsumer;

/** Foreground import. The site's normal request context ends at the first change of origin. */
final class CatalogDownload {
    private final Context app;
    private final String owner;
    static final String IMPORTING="正在导入书架";
    private final BiConsumer<CatalogDownload,String> status;
    private volatile HttpURLConnection active;
    private volatile InputStream local;
    private boolean cancelled, importing;

    CatalogDownload(Context context, String owner, BiConsumer<CatalogDownload,String> status) {
        this.app=context.getApplicationContext();
        this.owner=owner;
        this.status=status;
    }

    static URL checked(Context c,String link) throws IOException {
        try {
            URI u=new URI(link);
            boolean lab=c.getPackageName().equals("org.legado.plus.lab");
            if(u.getHost()==null || u.getRawUserInfo()!=null || u.getPort()==0 || u.getPort()>65535
                    || !(lab ? "http".equals(u.getScheme()) && "127.0.0.1".equals(u.getHost()) && u.getPort()>1024
                             : "https".equals(u.getScheme()))) throw new IOException();
            return u.toURL();
        } catch(URISyntaxException bad) { throw new IOException(); }
    }

    synchronized boolean cancel() {
        if(importing) return false;
        cancelled=true;
        InputStream input=local;
        if(input!=null) {
            try { input.close(); } catch(IOException ignored) {}
        }
        HttpURLConnection current=active;
        if(current!=null) new Thread(current::disconnect,"catalog-stop").start();
        return true;
    }

    private synchronized void check() throws IOException {
        if(cancelled || !owner.equals(DavAccount.get(app).id)) throw new InterruptedIOException();
    }

    static boolean bookContent(String type) {
        String mime=type.toLowerCase(Locale.ROOT);
        return !mime.contains("html") && !mime.contains("json") && !mime.startsWith("image/");
    }

    Books.Book importBlob(InputStream input,long size,String file) throws IOException {
        local=input;
        try(input) {
            check();
            return store(input,size,file);
        } finally { local=null; }
    }

    private Books.Book store(InputStream raw,long size,String file) throws IOException {
        try(Transfer stream=new Transfer(raw,size)) {
            Books.Book added=new Books(app).addNamed(stream,file);
            if(added.kindle && owner.equals(DavAccount.get(app).id)) {
                CloudShelf.membership(app,added,false);
                Sync.request(app);
            }
            return added;
        }
    }

    Books.Book run(URL url,String hint,SourceSessions site) throws IOException {
        for(int hop=0;hop<=5;hop++) {
            check();
            OnlineRequest.destination(app,url);
            HttpURLConnection h=(HttpURLConnection)url.openConnection();
            active=h;
            try {
                check();
                h.setConnectTimeout(12000);
                h.setReadTimeout(30000);
                h.setRequestProperty("Accept-Encoding","identity");
                h.setInstanceFollowRedirects(false);
                h.setUseCaches(false);
                if(site!=null) site.attach(h);
                int code=h.getResponseCode();
                if(site!=null) site.receive(h);
                if(code==301 || code==302 || code==303 || code==307 || code==308) {
                    String to=h.getHeaderField("Location");
                    if(to==null) throw new IOException();
                    URL next=checked(app,new URL(url,to).toExternalForm());
                    if(!OnlineRequest.sameOrigin(url.toString(),next.toString())) site=null;
                    url=next;
                    continue;
                }
                if(code==401 || code==403) throw new Failure("请在站内登录或检查下载权限",true);
                if(code==429) throw new Failure("站点限制了下载频率，请稍后重试",true);
                if(code==404 || code==410) throw new Failure("链接已失效，请在站内重新选择",false);
                if(code>=500 && code<600) throw new Failure("站点暂时不可用（"+code+"），请稍后重试",false);
                String mime=String.valueOf(h.getContentType());
                if(code!=200 || !bookContent(mime)) throw new IOException();
                String file=CatalogAttachment.resolve(url,h.getHeaderField("Content-Disposition"),hint,mime);
                return store(h.getInputStream(),h.getContentLengthLong(),file);
            } finally {
                active=null;
                h.disconnect();
            }
        }
        throw new IOException();
    }

    static final class Failure extends IOException {
        final boolean pauseBatch;
        Failure(String message,boolean pauseBatch) {
            super(message);
            this.pauseBatch=pauseBatch;
        }
    }

    // Gate publication at EOF, before Books makes its staged file visible.
    private final class Transfer extends FilterInputStream {
        final long size;
        long bytes, next;
        Transfer(InputStream in,long size) { super(in); this.size=size; }
        @Override public int read() throws IOException {
            byte[] one=new byte[1];
            return read(one,0,1)<0 ? -1 : one[0]&255;
        }
        @Override public int read(byte[] b,int off,int len) throws IOException {
            int n=super.read(b,off,len);
            synchronized(CatalogDownload.this) {
                if(cancelled) throw new InterruptedIOException();
                if(n<0 && !importing) {
                    check();
                    if(bytes==0 || size>=0 && bytes!=size) throw new IOException();
                    importing=true;
                    status.accept(CatalogDownload.this,IMPORTING);
                } else if(n>0) {
                    bytes+=n;
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(now>=next) {
                        next=now+200;
                        status.accept(CatalogDownload.this,size>0 ? "正在下载  "+bytes*100/size+"%" : "已下载  "+bytes/1024+" KiB");
                    }
                }
            }
            return n;
        }
    }
}
