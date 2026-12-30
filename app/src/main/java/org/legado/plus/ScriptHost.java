// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.security.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** The child never opens sockets. Bind each invocation to its original
 * rule and owner. Public libraries have a separate anonymous transport. */
final class ScriptHost {
    private final Context app;
    private final SourceRule rule;
    private final String site,owner;
    private final Object generation;
    private final boolean pages;
    private boolean searchPlan,disconnected;
    private int assets,libraryBytes,calls,received;

    ScriptHost(Context c,String id,SourceRule source,boolean interactive) {
        app=c.getApplicationContext(); owner=id; rule=source;
        site=source.item.url; pages=interactive;
        generation=SourceSessions.generation(app,owner,source);
    }

    static ScriptHost libraries(Context c,String owner,SourceRule rule) {
        return new ScriptHost(c,owner,rule,false);
    }

    static String prefix(Context c) {
        return "org.legado.plus.lab".equals(c.getPackageName()) ? "~" : "!";
    }
    String stage(String name,boolean snapshot) {
        searchPlan=pages && name.equals("request");
        return prefix(app)+(snapshot ? "+" : "")+(pages ? ">" : "")+name;
    }
    void check() throws IOException {
        OnlineRequest.check();
        if(!SourceSessions.current(app,owner,site,rule.version)
                || generation!=SourceSessions.generation(app,owner,rule))
            throw new Online.Problem("登录、账号或书源已变化，请重试");
    }

    byte[] handle(JSONObject event) throws IOException, JSONException {
        check();
        OnlineRequest.Transfer transfer=OnlineRequest.background.get();
        if(transfer!=null && transfer.linkPreview) throw new Online.Problem("分享预览不支持脚本请求");
        byte[] bytes;
        switch(event.getString("op")) {
            case "library":
                try {
                    if(++assets>8) throw new IOException();
                    bytes=library(event);
                    if((libraryBytes+=bytes.length)>512*1024) throw new IOException();
                } catch(InterruptedIOException cancelled) {
                    OnlineRequest.check();
                    throw new Online.Problem("书源脚本库加载超时");
                } catch(IOException | GeneralSecurityException bad) {
                    throw new Online.Problem("书源脚本库不可用，请检查地址、校验值或网络");
                }
                break;
            case "http":
                if(!pages || ++calls>8) throw new Online.Problem("书源脚本请求超出限制");
                if(disconnected) throw new Online.Problem("书源连接已中断，请重试");
                JSONObject reply=OnlineRequest.inlinePage(app,rule,event.getJSONObject("data"));
                if(reply.optInt("code")==0) {
                    // A search URL may fall back to local data after an optional
                    // probe. A partial chapter must never reach the cache.
                    if(!searchPlan) throw new Online.Problem("书源连接已中断，请重试");
                    disconnected=true;
                }
                // Match Kindle. Count UTF-8 response bodies, not the JSON
                // envelope (which escapes every quote in nested JSON).
                received+=reply.getString("body").getBytes(UTF_8).length;
                if(received>8*1024*1024) throw new Online.Problem("书源脚本累计响应超过 8 MiB");
                bytes=reply.toString().getBytes(UTF_8);
                if(bytes.length>8*1024*1024) throw new Online.Problem("书源脚本响应过大");
                break;
            default: throw new IOException("unknown parser operation");
        }
        check();
        return bytes;
    }

    private static final int LIMIT=256*1024;

    private byte[] library(JSONObject event) throws IOException,JSONException,GeneralSecurityException {
        String address=event.getString("url");
        String pin=event.isNull("digest") ? "" : event.getString("digest");
        URL url=OnlineRequest.target("",address);
        if(url.getRef()!=null || address.length()>2048 ||
                (pin.isEmpty() ? !OnlineRequest.sameOrigin(site,address) : !pin.matches("[a-f0-9]{64}")))
            throw new IOException();
        String identity=Wire.digest(owner+"\n"+rule.version+"\n"+address+"\n"+pin);
        File dir=app.getCacheDir();
        // Four candidates per bucket, 32 files in total. A second dependency
        // hashing to the same bucket should not cause repeated downloads.
        int start=(Integer.parseInt(identity.substring(0,2),16)%8)*4;
        MessageDigest sha=MessageDigest.getInstance("SHA-256");
        File slot=null;
        long now=System.currentTimeMillis(),oldest=Long.MAX_VALUE;
        for(int i=0;i<4;i++) {
            File entry=new File(dir,"reader-library-"+(start+i));
            long stamp=entry.lastModified(),age=now-stamp;
            if(slot==null || stamp<oldest) { slot=entry; oldest=stamp; }
            if(stamp==0 || entry.length()>LIMIT+132) continue;
            try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(entry)))) {
                if(!identity.equals(in.readUTF())) continue;
                slot=entry;
                if(age<0 || age>=(pin.isEmpty()?600000L:604800000L)) break;
                String stored=in.readUTF();
                byte[] data=read(in,-1);
                if(stored.equals(Wire.hex(sha.digest(data))) && (pin.isEmpty() || stored.equals(pin))) return data;
                break;
            } catch(InterruptedIOException cancelled) { throw cancelled; }
            catch(IOException miss) { /* missing or incomplete cache entry */ }
        }
        OnlineRequest.destination(app,url);
        // Use no profile, cookie handler, authentication challenge or redirects.
        if(CookieHandler.getDefault()!=null) throw new IOException();
        HttpURLConnection conn=(HttpURLConnection)url.openConnection();
        OnlineRequest.Transfer transfer=OnlineRequest.background.get();
        byte[] data;
        try {
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(6000); conn.setReadTimeout(8000);
            conn.setRequestProperty("Accept-Encoding","identity");
            if(transfer!=null) transfer.begin(conn);
            if(conn.getResponseCode()!=200 || conn.getHeaderField("Content-Range")!=null) throw new IOException();
            try(InputStream in=conn.getInputStream()) { data=read(in,conn.getContentLengthLong()); }
        } finally {
            if(transfer!=null) transfer.end(conn);
            conn.disconnect();
        }
        String hash=Wire.hex(sha.digest(data));
        if(!pin.isEmpty() && !pin.equals(hash)) throw new IOException();
        String code=UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString().trim();
        if(code.isEmpty() || code.startsWith("<") || code.indexOf(0)>=0) throw new IOException();
        File tmp=null;
        try {
            tmp=File.createTempFile("reader-library-",".tmp",dir);
            try(DataOutputStream out=new DataOutputStream(new FileOutputStream(tmp))) {
                out.writeUTF(identity); out.writeUTF(hash); out.write(data);
            }
            Files.move(tmp.toPath(),slot.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } catch(IOException ignored) { /* cache is optional */ }
        finally { if(tmp!=null) tmp.delete(); }
        return data;
    }

    private static byte[] read(InputStream in,long expected) throws IOException {
        if(expected>LIMIT) throw new IOException();
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buf=new byte[8192];
        for(int n;(n=in.read(buf))>=0;) {
            OnlineRequest.check();
            if(out.size()+n>LIMIT) throw new IOException();
            out.write(buf,0,n);
        }
        if(out.size()==0 || expected>=0 && out.size()!=expected) throw new IOException();
        return out.toByteArray();
    }
}
