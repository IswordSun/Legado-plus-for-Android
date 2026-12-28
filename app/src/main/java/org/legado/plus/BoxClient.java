// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Native subset of LegadoBox's LAN protocol. No WebDAV or source credentials. */
final class BoxClient {
    static class Problem extends IOException {
        Problem(String message) { super(message); }
    }
    static final class PairAgain extends Problem {
        PairAgain() { super("请重新连接 Kindle 并核对工具箱验证码"); }
        PairAgain(String message) { super(message); }
    }

    private static final String KEY="plus-box-v1";
    private final SharedPreferences prefs;
    final String address;
    String id="",name="";
    private String token="";
    private volatile HttpURLConnection pending;
    private volatile boolean closed;

    void cancel() {
        closed=true;
        HttpURLConnection connection=pending;
        if(connection!=null) connection.disconnect();
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(KEY,0); }
    private BoxClient(Context c,String address) {
        this.prefs=prefs(c);
        this.address=address;
    }

    static BoxClient selected(Context c) { return saved(c,prefs(c).getString("active","")); }
    static BoxClient saved(Context c,String id) {
        try {
            JSONObject row=new JSONObject(prefs(c).getString("device."+id,""));
            BoxAddress addr=BoxAddress.parse(row.getString("address"),c.getPackageName().endsWith(".lab"));
            if(addr==null) return null;
            BoxClient client=new BoxClient(c,addr.address);
            client.id=id;
            client.name=row.getString("name");
            return client;
        } catch(Exception e) { return null; }
    }

    static List<BoxClient> devices(Context c) {
        List<BoxClient> all=new ArrayList<>();
        for(String entry:prefs(c).getAll().keySet()) if(entry.startsWith("device.")) {
            BoxClient item=saved(c,entry.substring(7));
            if(item!=null) all.add(item);
        }
        all.sort((a,b)->a.name.compareToIgnoreCase(b.name));
        return all;
    }

    void forget() {
        SharedPreferences.Editor edit=prefs.edit().remove("device."+id);
        if(id.equals(prefs.getString("active",""))) edit.remove("active");
        edit.apply();
    }

    private static synchronized SecretKey key() throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        SecretKey current=(SecretKey)store.getKey(KEY,null);
        if(current!=null) return current;
        KeyGenerator generator=KeyGenerator.getInstance("AES","AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    private byte[] binding() { return (id+"@"+address).getBytes(UTF_8); }

    Runnable prepareSave() throws Exception {
        JSONObject row=new JSONObject().put("name",name).put("address",address);
        if(!token.isEmpty()) {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key());
            cipher.updateAAD(binding());
            row.put("iv",Base64.encodeToString(cipher.getIV(),Base64.NO_WRAP));
            row.put("sealed",Base64.encodeToString(cipher.doFinal(token.getBytes(UTF_8)),Base64.NO_WRAP));
        }
        String encoded=row.toString();
        return ()->prefs.edit().putString("device."+id,encoded).putString("active",id).apply();
    }

    private String unseal() {
        try {
            JSONObject row=new JSONObject(prefs.getString("device."+id,""));
            if(!address.equals(row.getString("address")) || !row.has("sealed")) return "";
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,key(),new GCMParameterSpec(128,Base64.decode(row.getString("iv"),0)));
            cipher.updateAAD(binding());
            return new String(cipher.doFinal(Base64.decode(row.getString("sealed"),0)),UTF_8);
        } catch(Exception unavailable) { return ""; }
    }

    static BoxClient at(Context c,BoxAddress address) {
        return new BoxClient(c,address.address);
    }

    // Check the public identity before sending any saved credential, including on DHCP reuse.
    private boolean identify() throws Exception {
        token="";
        JSONObject status=get("auth/status");
        String found=status.optString("deviceId","");
        if(!found.matches("[A-Za-z0-9_.-]{1,128}")) throw new Problem("该地址没有可用的 LegadoBox 服务");
        if(!id.isEmpty() && !id.equals(found)) throw new PairAgain("此地址的 Kindle 已变更，请重新添加");
        id=found;
        name=status.optString("deviceAlias","").trim();
        if(name.isEmpty()) name=status.optString("deviceName","Kindle");
        if(name.length()>60) name=name.substring(0,60);
        return status.getBoolean("requirePin");
    }

    boolean connect(String pair,String pin) throws Exception {
        if(!identify()) return true;
        if(!pair.isEmpty() || !pin.isEmpty()) {
            String clientKey=prefs.getString("phone",null);
            if(clientKey==null) {
                clientKey=UUID.randomUUID().toString();
                prefs.edit().putString("phone",clientKey).apply();
            }
            JSONObject body=new JSONObject().put("clientName","开源阅读plus").put("clientKey",clientKey);
            boolean qr=!pair.isEmpty();
            if(qr) body.put("code",pair);
            else body.put("pin",pin).put("trustDevice",true);
            JSONObject bound=post(qr?"auth/pair":"auth/verify",body);
            if(!id.equals(bound.optString("deviceId",id))) throw new PairAgain();
            token=bound.optString("clientToken","");
            if(!token.matches("[A-Za-z0-9._~-]{8,512}")) throw new Problem("工具箱未返回配对凭据，请检查授权设置");
        } else token=unseal();
        if(token.isEmpty()) return false;
        JSONObject check=get("auth/status");
        return id.equals(check.optString("deviceId")) && check.optBoolean("authenticated") && check.optBoolean("trusted");
    }

    void reconnect() throws Exception {
        if(!connect("","")) throw new PairAgain();
    }

    private HttpURLConnection open(String path) throws IOException {
        HttpURLConnection http=(HttpURLConnection)new URL("http://"+address+"/api/"+path).openConnection();
        http.setConnectTimeout(4000);
        http.setReadTimeout(12000);
        http.setUseCaches(false);
        http.setInstanceFollowRedirects(false);
        http.setRequestProperty("User-Agent","LegadoPlus/Android");
        if(!token.isEmpty()) http.setRequestProperty("Authorization","Bearer "+token);
        pending=http;
        if(closed) {
            http.disconnect();
            throw new Problem("操作已取消");
        }
        return http;
    }

    private JSONObject response(HttpURLConnection http) throws Exception {
        int code=http.getResponseCode();
        if(code<0) throw new IOException("连接中断");
        if(code==401 || code==403) {
            if(!token.isEmpty()) throw new PairAgain();
            throw new Problem("验证码有误或二维码已失效，请核对 Kindle 屏幕");
        }
        if(code==429) throw new Problem("验证次数过多，请稍后再试");
        if(code==507) throw new Problem("Kindle 可用空间不足，请清理空间后重试");
        if(code>=300 && code<400) throw new Problem("工具箱地址发生跳转，已停止连接");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream in=code>=400?http.getErrorStream():http.getInputStream()) {
            if(in!=null) {
                byte[] buf=new byte[16384];
                for(int n;(n=in.read(buf))!=-1;) {
                    if(bytes.size()+n>8*1024*1024) throw new Problem("数据量过大，请改用跨端同步");
                    bytes.write(buf,0,n);
                }
            }
        }
        JSONObject data;
        try { data=new JSONObject(bytes.toString("UTF-8")); }
        catch(Exception invalid) {
            if(code>=200 && code<300 && "POST".equals(http.getRequestMethod())
                    && "/api/books".equals(http.getURL().getPath())) throw new IOException("传书回执不完整",invalid);
            throw new Problem("请检查 LegadoBox 地址和版本（HTTP "+code+"）");
        }
        if(code>=400 || !data.optBoolean("ok",false)) {
            String msg=data.optString("error","操作失败（HTTP "+code+"）");
            throw new Problem(msg.substring(0,Math.min(160,msg.length())));
        }
        return data;
    }

    JSONObject get(String path) throws Exception {
        HttpURLConnection http=open(path);
        try { return response(http); } finally { pending=null; http.disconnect(); }
    }

    JSONObject post(String path,JSONObject body) throws Exception {
        HttpURLConnection http=open(path);
        try {
            byte[] bytes=body.toString().getBytes(UTF_8);
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type","application/json");
            http.setFixedLengthStreamingMode(bytes.length);
            try(OutputStream out=http.getOutputStream()) { out.write(bytes); }
            return response(http);
        } finally { pending=null; http.disconnect(); }
    }

    interface Progress { void update(long bytes); }

    void receive(Books books,JSONObject book) throws Exception {
        String url=book.getString("bookUrl");
        if(!url.matches("local://[0-9a-f]{64}")) throw new Problem("缺少原书校验信息，无法下载");
        HttpURLConnection http=open("shelf/download?id="+URLEncoder.encode(book.getString("id"),"UTF-8"));
        try {
            http.setReadTimeout(60000);
            int code=http.getResponseCode();
            if(code==401 || code==403) throw new PairAgain();
            if(code!=200) throw new Problem("Kindle 上的原书暂不可用");
            String header=http.getHeaderField("Content-Disposition");
            java.util.regex.Matcher match=java.util.regex.Pattern.compile(
                    "(?i)\\.(txt|epub|mobi|azw3)\"?\\s*$").matcher(header==null?"":header);
            if(!match.find()) throw new Problem("这本书的格式暂不支持下载");
            String type=match.group(1).toLowerCase(java.util.Locale.ROOT);
            try(InputStream in=http.getInputStream()) {
                books.addCloud(in,url,book.getString("name"),book.optString("author"),false,type);
            } catch(IOException invalid) { throw new Problem("下载中断或原书校验失败，未导入书架"); }
        } finally { pending=null; http.disconnect(); }
    }

    JSONObject send(InputStream input,long size,String filename,boolean source,Progress progress) throws Exception {
        if(size<=0) throw new Problem("文件为空或大小未知，请先保存到手机");
        String path=source?"sources?mode=merge":"books?target=legado&filename="+URLEncoder.encode(filename,"UTF-8").replace("+","%20");
        HttpURLConnection http=open(path);
        try {
            String boundary="plus"+UUID.randomUUID();
            byte[] start=source?("--"+boundary+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"sources.json\"\r\nContent-Type: application/json\r\n\r\n").getBytes(UTF_8):new byte[0];
            byte[] end=source?("\r\n--"+boundary+"--\r\n").getBytes(UTF_8):new byte[0];
            // LegadoBox allows up to 120, 300 or 600 seconds for the import worker.
            http.setReadTimeout(size>(128L<<20)?620000:size>(32L<<20)?320000:140000);
            http.setDoOutput(true);
            http.setRequestProperty("Content-Type",source?"multipart/form-data; boundary="+boundary:"application/octet-stream");
            http.setFixedLengthStreamingMode(size+start.length+end.length);
            try(OutputStream out=http.getOutputStream()) {
                out.write(start);
                long sent=0, last=0;
                byte[] buf=new byte[65536];
                for(int n;(n=input.read(buf))!=-1;) {
                    if(Thread.currentThread().isInterrupted()) throw new Problem("已取消传输");
                    out.write(buf,0,n);
                    sent+=n;
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(sent==size || now-last>=250) { progress.update(sent); last=now; }
                }
                out.write(end);
            }
            return response(http);
        } finally { pending=null; http.disconnect(); }
    }

    static String error(Exception e) {
        if(e instanceof Problem) return e.getMessage();
        if(e instanceof java.net.SocketTimeoutException) return "连接超时，请核对 Kindle 上的结果后再试";
        if(e instanceof org.json.JSONException) return "工具箱数据格式不兼容，请检查版本";
        if(e instanceof java.security.GeneralSecurityException) return "无法保存配对，请先解锁手机";
        return "未能连接，请确认 Kindle 已唤醒、工具箱正在运行，且两台设备连着同一 Wi-Fi";
    }
}
