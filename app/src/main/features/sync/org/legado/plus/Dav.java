// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.*;
import java.net.*;
import java.util.*;
import javax.net.ssl.*;
import org.json.*;

/** Serial, bounded WebDAV client. Every mutable document is written with a validator. */
final class Dav {
    static final String ROOT="kindle-legado/legado/"; // V1, read only
    static final int LIMIT=4*1024*1024, TIMEOUT=15000;
    private final String base, authorization;
    private final DavAccount account;
    static final String RESOURCES=ROOT+"files_v1/";
    private final Set<String> directories=new HashSet<>();
    private final DavLayout layout=new DavLayout(this);
    final DavBooks books=new DavBooks(this);
    static class Problem extends IOException {
        Problem(String message) { super(message); }
    }
    static final class DifferentFile extends Problem {
        DifferentFile(){ super("云端同名文件内容不一致"); }
    }
    Dav(DavAccount cfg) throws Exception {
        account=cfg;
        cfg.checkTransport();
        base=cfg.url;
        authorization=cfg.authorization();
    }
    static void probe(DavAccount saved,String address,String username,String secret,boolean allowHttp) throws Exception {
        String url=DavEndpoint.normalize(address,allowHttp),user=username.trim();
        if(user.isEmpty() || user.contains(":") || user.contains("\n") || user.contains("\r") ||
                (secret.isEmpty() && !(url.equals(saved.url) && user.equals(saved.user))))
            throw new Problem("请填写完整的 WebDAV 地址、账号和密码");
        int result=directoryRequest(new URL(url),"PROPFIND",secret.isEmpty()?saved.authorization():DavAccount.basic(user,secret));
        check(result);
    }
    HttpURLConnection connect(String path) throws IOException {
        // Background covers and originals can outlive the settings screen.
        account.checkTransport();
        HttpURLConnection c=(HttpURLConnection)new URL(base+path).openConnection();
        c.setConnectTimeout(TIMEOUT);
        c.setReadTimeout(TIMEOUT);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept-Encoding","identity");
        c.setRequestProperty("Authorization",authorization);
        c.setRequestProperty("Cache-Control","no-cache");
        return c;
    }
    static void check(int code) throws Problem {
        if(code<200 || code>=300) android.util.Log.w("LegadoDAV","response http="+code);
        if (code==401 || code==403) throw new Problem("请检查 WebDAV 账号、应用密码和读写权限");
        if (code==429 || code==503) throw new Problem("服务器繁忙，请稍后重试");
        if (code>=300 && code<400) throw new Problem("地址发生跳转，请填写最终的 WebDAV 地址");
        if (code<200 || code>=300) throw new Problem("WebDAV 返回 "+code+"，请检查地址和目录权限");
    }
    // Some Android HttpURLConnection implementations reject extension methods.
    // We only need the status for MKCOL and Depth: 0 PROPFIND. Verify the TLS hostname.
    private static int directoryRequest(URL url,String method,String authorization) throws IOException {
        return directoryRequest(url,method,authorization,"");
    }
    private static int directoryRequest(URL url,String method,String authorization,String extra) throws IOException {
        int port=url.getPort()==-1 ? url.getDefaultPort() : url.getPort();
        try (Socket socket=new Socket()) {
            socket.connect(new InetSocketAddress(url.getHost(),port),TIMEOUT);
            socket.setSoTimeout(TIMEOUT);
            Socket channel=socket;
            if ("https".equals(url.getProtocol())) {
                SSLSocket tls=(SSLSocket)((SSLSocketFactory)SSLSocketFactory.getDefault())
                        .createSocket(socket,url.getHost(),port,true);
                SSLParameters p=tls.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(p);
                tls.startHandshake();
                channel=tls;
            }
            OutputStream out=channel.getOutputStream();
            out.write((method+" "+url.getFile()+" HTTP/1.1\r\nHost: "+url.getAuthority()+extra+
                    ("PROPFIND".equals(method)?"\r\nDepth: 0":"")+"\r\nAuthorization: "+authorization+"\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(UTF_8));
            out.flush();
            InputStream in=channel.getInputStream();
            StringBuilder status=new StringBuilder();
            while(status.length()<128) {
                int ch=in.read();
                if(ch==-1 || ch=='\r' || ch=='\n') break;
                status.append((char)ch);
            }
            if(!status.toString().matches("HTTP/1\\.[01] [0-9]{3}( .*)?")) throw new IOException();
            return Integer.parseInt(status.substring(9,12));
        }
    }
    private void mkdir(String dir) throws IOException {
        HttpURLConnection c=connect(dir);
        int code;
        try {
            try { c.setRequestMethod("MKCOL"); code=c.getResponseCode(); }
            catch (ProtocolException unsupported) { code=directoryRequest(c.getURL(),"MKCOL",authorization); }
            if (code!=405) check(code);
        } finally { c.disconnect(); }
    }
    private static String validator(HttpURLConnection c) throws Problem {
        String tag=c.getHeaderField("ETag");
        for (Map.Entry<String,List<String>> header:c.getHeaderFields().entrySet()) {
            if ("ETag".equalsIgnoreCase(header.getKey()) && header.getValue().size()!=1) tag=null;
        }
        if (tag==null || tag.regionMatches(true,0,"W/",0,2) ||
                !(tag.matches("\"[!#-~]*\"") || tag.matches("[!-~&&[^\",*]]+")))
            throw new Problem("服务器没有提供可安全写入的 ETag，已停止覆盖");
        return tag;
    }

    static final class Snapshot {
        final String text, tag;
        final ShelfDocument shelf;
        Snapshot(String text,String tag) { this.text=text; this.tag=tag; shelf=null; }
        Snapshot(ShelfDocument shelf,String tag) { this.shelf=shelf; this.tag=tag; text=null; }
    }

    static boolean missingParent(HttpURLConnection c) throws IOException {
        try(InputStream in=c.getErrorStream()) {
            if(in==null) return false;
            byte[] data=new byte[8193];
            int size=0;
            for(int n;size<data.length && (n=in.read(data,size,data.length-size))!=-1;) size+=n;
            if(size==data.length) return false;
            org.xmlpull.v1.XmlPullParser xml=android.util.Xml.newPullParser();
            xml.setInput(new ByteArrayInputStream(data,0,size),"UTF-8");
            if(xml.nextTag()!=xml.START_TAG || !"error".equals(xml.getName())) return false;
            boolean missing=false;
            while(xml.next()!=xml.END_DOCUMENT) {
                if(xml.getEventType()==xml.START_TAG && xml.getDepth()==2 && "exception".equals(xml.getName()))
                    missing|="AncestorsNotFound".equals(xml.nextText().trim());
            }
            return missing;
        } catch(org.xmlpull.v1.XmlPullParserException invalid) { return false; }
    }
    static Object parse(String text) throws JSONException {
        JSONTokener reader=new JSONTokener(text);
        Object value=reader.nextValue();
        if(reader.nextClean()!=0 || text.indexOf(0)>=0) throw new JSONException("extra data");
        return value;
    }
    JSONObject read(String name) throws Exception {
        if(name.equals("library_v1")) return layout.library(null);
        Snapshot doc=get(DavLayout.path(name),false,false);
        if(doc==null) doc=get(ROOT+name+".json",false,false);
        if(doc==null) return null;
        Object value=parse(doc.text);
        if(!(value instanceof JSONObject)) throw new JSONException("document");
        return (JSONObject)value;
    }
    // Android's HTTP stack may wrap EOFException as "unexpected end of stream on
    // Connection{...}". Never log the exception message: it may contain a URL.
    static boolean interrupted(String stage,IOException error) {
        if(error instanceof Problem || error instanceof SSLException ||
                Thread.currentThread().isInterrupted()) return false;
        String detail=error.getMessage();
        boolean eof=error instanceof EOFException || (detail!=null &&
                (detail.startsWith("unexpected end of stream") || detail.startsWith("unexpected end of file")));
        if(!eof && !(error instanceof SocketException) && !(error instanceof SocketTimeoutException)) return false;
        android.util.Log.w("LegadoDAV",stage+" interrupted ("+(eof ? "EOF" : error.getClass().getSimpleName())+")");
        return true;
    }
    Snapshot get(String path,boolean conditional,boolean retry) throws IOException,JSONException {
        try {
            return getOnce(path,conditional,retry);
        } catch(IOException lost) {
            if(!interrupted(path.equals(ROOT+"shelf_edits_v1.json")?"GET membership":"GET metadata",lost)) throw lost;
            android.os.SystemClock.sleep(160);
            return getOnce(path,conditional,retry);
        }
    }
    private Snapshot getOnce(String path,boolean conditional,boolean retry) throws IOException,JSONException {
        HttpURLConnection c=connect(path);
        try {
            int code=c.getResponseCode();
            if (code==404 || (code==409 && missingParent(c))) return null;
            String etag=c.getHeaderField("ETag");
            if(conditional && retry && etag!=null && etag.regionMatches(true,0,"W/",0,2)) {
                c.disconnect();
                android.os.SystemClock.sleep(1100);
                return getOnce(path,true,false);
            }
            check(code);
            if (code!=200) throw new Problem("服务器没有返回完整的同步文件");
            String tag=conditional ? validator(c) : null;
            if(conditional && (path.equals(ROOT+ShelfDocument.DOMAIN+".json") || path.equals(DavLayout.RULES))) {
                try(InputStream in=c.getInputStream()) {
                    return new Snapshot(ShelfDocument.read(in,c.getContentLengthLong(),path.equals(DavLayout.RULES)),tag);
                }
            }
            try (InputStream in=c.getInputStream(); ByteArrayOutputStream b=new ByteArrayOutputStream()) {
                byte[] buffer=new byte[8192];
                int limit=path.startsWith(ROOT+"book_file_") ? 1024 :
                        path.startsWith(ROOT+"cover_thumbnail_") ? 283994 :
                        ResourceSync.index(path) ? ResourceSync.INDEX_BYTES :
                        (path.equals(ROOT+ReadingStats.DOMAIN+".json") || path.equals(DavLayout.path(ReadingStats.DOMAIN))) ? ReadingLedger.LIMIT :
                        (path.equals(ROOT+"annotations_v1.json") || path.equals(DavLayout.path("annotations_v1"))) ? ShelfDocument.LIMIT :
                        path.equals(ROOT+ShelfDocument.DOMAIN+".json") ? ShelfDocument.LIMIT : LIMIT;
                for (int n;(n=in.read(buffer))!=-1;) {
                    if (b.size()+n>limit) throw new Problem("同步文件超出 Kindle 兼容上限");
                    b.write(buffer,0,n);
                }
                if(c.getContentLengthLong()>=0 && c.getContentLengthLong()!=b.size()) throw new EOFException("incomplete DAV document");
                String text=UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b.toByteArray())).toString();
                return new Snapshot(text,tag);
            }
        } finally { c.disconnect(); }
    }

    interface WriteBody { void write(OutputStream out) throws IOException; }
    static final class Body {
        final int length;
        final WriteBody writer;
        Body(int length,WriteBody writer) { this.length=length; this.writer=writer; }
        Body(byte[] bytes) { this(bytes.length,out->out.write(bytes)); }
    }

    private void ensure(String path) throws IOException {
        if(!path.startsWith(DavLayout.ROOT)) throw new IOException("not a V2 destination");
        String folder=path.substring(0,path.lastIndexOf('/')+1);
        if(!directories.contains(DavLayout.ROOT)) { mkdir(DavLayout.ROOT); directories.add(DavLayout.ROOT); }
        if(!directories.contains(folder)) { mkdir(folder); directories.add(folder); }
    }

    boolean put(String path,String tag,Body body,File file) throws IOException {
        if(!path.startsWith(DavLayout.ROOT)) throw new IOException("V1 is read only");
        if(tag==null) ensure(path);
        boolean json=file==null && path.endsWith(".json");
        java.security.MessageDigest digest=null;
        if(json && tag==null) {
            try { digest=java.security.MessageDigest.getInstance("SHA-256"); }
            catch(java.security.NoSuchAlgorithmException unavailable) { throw new IOException(unavailable); }
        }
        HttpURLConnection c=connect(path);
        try {
            c.setRequestMethod("PUT");
            c.setRequestProperty(tag==null ? "If-None-Match":"If-Match",tag==null ? "*":tag);
            c.setRequestProperty("Content-Type",json ? "application/json; charset=utf-8":"application/octet-stream");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(file==null ? body.length : file.length());
            try (OutputStream out=c.getOutputStream()) {
                if (file==null) body.writer.write(digest==null?out:new java.security.DigestOutputStream(out,digest));
                else try (InputStream in=new FileInputStream(file)) {
                    byte[] buffer=new byte[32768];
                    for (int n;(n=in.read(buffer))!=-1;) out.write(buffer,0,n);
                }
            }
            int code=c.getResponseCode();
            if (code==412) return false;
            check(code);
            if(digest!=null && !verified(path,Wire.hex(digest.digest()),body.length,null))
                throw new Problem("未读回新同步文件，已保留旧目录");
            return true;
        } finally { c.disconnect(); }
    }
    interface Merge { boolean apply(JSONObject doc) throws Exception; }
    private interface Decoder<T> { T read(Snapshot previous) throws Exception; }
    private interface Update<T> { Body apply(T current,boolean legacy) throws Exception; }

    interface Migration { void prepare(JSONObject old) throws Exception; }
    JSONObject sync(String name,String empty,Merge merge) throws Exception {
        return sync(name,empty,merge,null);
    }
    JSONObject sync(String name,String empty,Merge merge,Migration migration) throws Exception {
        if(name.equals("library_v1")) return layout.library(merge);
        boolean stats=ReadingStats.DOMAIN.equals(name);
        boolean index=ResourceSync.index(ROOT+name+".json");
        return update(name,stats?ReadingLedger.LIMIT:index?ResourceSync.INDEX_BYTES:
                name.equals("annotations_v1")?ShelfDocument.LIMIT:LIMIT,
                index?"PUT reading resources":stats?"PUT reading statistics":
                EditionSync.DOMAIN.equals(name)?"PUT shelf editions":
                CoverSync.EDITS.equals(name) || CoverSync.ORIGINALS.equals(name)?"PUT covers":null,previous->{
            String text=previous==null?empty:previous.text;
            Object value=stats?ReadingLedger.parse(text,true):parse(text);
            if(!(value instanceof JSONObject)) throw new JSONException("sync");
            return (JSONObject)value;
        },(current,legacy)->{
            if(legacy && migration!=null) migration.prepare(current);
            return merge.apply(current)?new Body(current.toString().getBytes(UTF_8)):null;
        });
    }
    Map<String,GroupData.Change<Boolean>> sourceEdits(Map<String,GroupData.Change<Boolean>> local) throws Exception {
        return update(SourceSync.DOMAIN,LIMIT,"PUT source edits",
                previous->SourceSync.changes(previous==null?"{}":previous.text),
                (cloud,legacy)->SourceSync.mergeEdits(cloud,local)?
                        new Body(SourceSync.ledger(cloud).toString().getBytes(UTF_8)):null);
    }
    GroupData organization(GroupData local,SourceSync sources) throws Exception {
        return layout.organization(local,sources);
    }
    // Only merges of immutable revisions can be replayed after a lost PUT response.
    // A fresh GET on every attempt also keeps concurrent changes in the sources map.
    private <T> T update(String name,int limit,String replay,Decoder<T> decoder,Update<T> merge) throws Exception {
        String path=DavLayout.path(name);
        for (int attempt=0;attempt<4;attempt++) {
            Snapshot was=get(path,true,true);
            Snapshot prior=was==null?get(ROOT+name+".json",true,true):null;
            T current=decoder.read(was==null?prior:was);
            Body changed=merge.apply(current,prior!=null);
            if(changed==null && prior!=null) changed=new Body(prior.text.getBytes(UTF_8));
            if(changed==null) return current;
            if(changed.length>limit) throw new Problem("同步文件超过 "+(limit<1048576?limit/1024+" KiB":limit/1048576+" MiB")+"，已保留原文件");
            try {
                if(put(path,was==null ? null : was.tag,changed,null)) return current;
            } catch(IOException lost) {
                if(replay==null || attempt==3 || !interrupted(replay,lost)) throw lost;
            }
        }
        throw new Problem("其他设备也在写入，稍后再同步");
    }

    void publishThumbnail(String hash,byte[] png) throws Exception {
        if(!hash.matches("[a-f0-9]{64}") || !CloudCovers.valid(png,hash)) throw new IOException("invalid thumbnail");
        String path=DavLayout.COVERS+hash+".png";
        try { put(path,null,new Body(png),null); }
        catch(IOException lost) { if(!interrupted("PUT cover thumbnail",lost)) throw lost; }
        if(!verified(path,hash,png.length,null)) throw new Problem("云端封面校验失败，已保留本机修改");
    }

    byte[] thumbnail(String hash) throws Exception {
        if(!hash.matches("[a-f0-9]{64}")) throw new IOException("invalid thumbnail id");
        HttpURLConnection c=connect(DavLayout.COVERS+hash+".png");
        try {
            int code=c.getResponseCode();
            if(!missing(c,code)) {
                check(code);
                if(code!=200 || c.getContentLengthLong()>CloudCovers.MAX) throw new IOException("cover length");
                try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                    byte[] buf=new byte[8192];
                    for(int n;(n=in.read(buf))!=-1;) {
                        if(out.size()+n>CloudCovers.MAX) throw new IOException("cover length");
                        out.write(buf,0,n);
                    }
                    byte[] data=out.toByteArray();
                    if(!CloudCovers.valid(data,hash)) throw new IOException("invalid cover");
                    return data;
                }
            }
        } finally { c.disconnect(); }
        String encoded=scalar("cover_thumbnail_"+hash);
        if(encoded==null || encoded.length()>((CloudCovers.MAX+2)/3)*4 || encoded.length()%4!=0)
            throw new IOException("thumbnail length");
        byte[] bytes=Base64.getDecoder().decode(encoded);
        publishThumbnail(hash,bytes);
        return bytes;
    }

    String scalar(String name) throws Exception {
        if(!name.matches("(?:book_file_|cover_thumbnail_)[a-f0-9]{64}")) throw new JSONException("scalar");
        Snapshot location=get(ROOT+name+".json",false,false);
        if(location==null) return null;
        Object value=parse(location.text);
        if(!(value instanceof String)) throw new JSONException("location");
        return (String)value;
    }
    static boolean missing(HttpURLConnection c,int code) throws IOException {
        return code==404 || (code==409 && missingParent(c));
    }

    // COPY never replaces a name claimed by another client. The caller checks
    // the actual bytes before registering a book or installing a resource.
    boolean copy(String source,String path) throws IOException {
        ensure(path);
        account.checkTransport();
        int code=directoryRequest(new URL(base+source),"COPY",authorization,
                "\r\nDestination: "+new URL(base+path).toExternalForm()+"\r\nOverwrite: F");
        if(code==200 || code==201 || code==204 || code==412) return true;
        if(code!=400 && code!=403 && code!=404 && code!=405 && code!=409 && code!=501 && code!=502) check(code);
        return false;
    }

    void copyResource(ResourceSync.Item item) throws IOException {
        copy(RESOURCES+item.filename(),DavLayout.resource(item));
    }

    void publishResource(ResourceSync.Item item,File file) throws Exception {
        String path=DavLayout.resource(item);
        if(file.length()!=item.bytes()) throw new Problem("本机文件已更改，请重新同步");
        try {
            if(put(path,null,null,file)) return;
        } catch(IOException lost) {
            if(!interrupted("PUT reading resource",lost)) throw lost;
        }
        // A concurrent PUT or interrupted response can leave an orphaned file.
        if(!verified(path,item.id(),item.bytes(),null)) throw new Problem("云端资源未写入");
    }

    void downloadResource(ResourceSync.Item item,File target) throws Exception {
        boolean legacy;
        try(FileOutputStream output=new FileOutputStream(target)) {
            legacy=!verified(DavLayout.resource(item),item.id(),item.bytes(),output);
            if(legacy && !verified(RESOURCES+item.filename(),item.id(),item.bytes(),output))
                throw new Problem("云端资源不存在");
            output.getFD().sync();
        }
        if(legacy) publishResource(item,target);
    }

    boolean verified(String path,String hash,long size,OutputStream out) throws IOException {
        return verified(path,hash,size,out,true);
    }
    boolean verified(String path,String hash,long limit,OutputStream out,boolean exact) throws IOException {
        return verify(path,hash,limit,out,exact,null);
    }
    // Never trust a filename as proof of ownership. Verify streamed bytes,
    // then condition DELETE on the same version, including Nutstore's bare tag.
    void deleteOriginal(String path,String hash) throws IOException {
        if(!path.startsWith(DavLayout.BOOKS) || !hash.matches("[a-f0-9]{64}")) throw new DifferentFile();
        String[] tag=new String[1];
        if(!verify(path,hash,1L<<32,null,false,tag)) return;
        HttpURLConnection c=connect(path);
        try {
            c.setRequestMethod("DELETE");
            c.setRequestProperty("If-Match",tag[0]);
            int code=c.getResponseCode();
            if(code==404 || code==204 || code==200) return;
            if(code==412) throw new Problem("云端原书已变化，未删除，请重新同步");
            check(code);
            throw new Problem("云端尚未确认删除，请重新同步");
        } finally { c.disconnect(); }
    }
    private boolean verify(String path,String hash,long limit,OutputStream out,boolean exact,String[] tag) throws IOException {
        long remaining=limit;
        HttpURLConnection c=connect(path);
        try {
            int code=c.getResponseCode();
            if(missing(c,code)) return false;
            check(code);
            if(code!=200) throw new Problem("服务器没有返回完整文件");
            if(tag!=null) tag[0]=validator(c);
            long length=c.getContentLengthLong();
            if(length>limit || (exact && length>=0 && length!=limit)) throw new DifferentFile();
            java.security.MessageDigest md=TxtIndex.sha256();
            try(InputStream in=c.getInputStream()) {
                byte[] buf=new byte[32768];
                for(int n;(n=in.read(buf))!=-1;) {
                    if((remaining-=n)<0) throw new DifferentFile();
                    md.update(buf,0,n);
                    if(out!=null) out.write(buf,0,n);
                }
            }
            if((exact && remaining!=0) || remaining==limit || !Wire.hex(md.digest()).equals(hash))
                throw new DifferentFile();
            return true;
        } finally { c.disconnect(); }
    }

    Books.Book fetch(Books store,Books.Book b) throws Exception {
        return books.fetch(store,b);
    }

    Books.Book download(String path,Books store,Books.Book b,String type) throws Exception {
        HttpURLConnection c=connect(path);
        try {
            int code=c.getResponseCode();
            if(missing(c,code)) return null;
            check(code);
            if(code!=200) throw new Problem("服务器没有返回完整原书");
            try(InputStream in=c.getInputStream()) { return store.addCloud(in,b.id,b.title,b.author,true,type); }
        } finally { c.disconnect(); }
    }
}
