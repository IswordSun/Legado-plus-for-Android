// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.ZipFile;

/** One user-initiated operation. No account, reading history or device identifier is sent. */
final class AppUpdate {
    static final String REPO="IswordSun/Legado-plus-for-Android";
    static final String RELEASES="https://github.com/"+REPO+"/releases/";
    static final String MIRROR="https://gh-proxy.com/";
    private static final int MAX_FEED=512*1024, MAX_APK=128*1024*1024;
    record Release(String version,String notes,String name,int size,String sha) {}
    interface Progress { void percent(int value); }
    static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    private final Context context;
    private final boolean mirror;
    private volatile boolean cancelled;
    AppUpdate(Context c,boolean mirror) {
        context=c.getApplicationContext();
        this.mirror=mirror;
    }
    void cancel() { cancelled=true; }
    private void check() throws InterruptedIOException {
        if(cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }

    static String current(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(),0).versionName; }
        catch(PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
    }

    private static String abi() throws Problem {
        for(String arch:Build.SUPPORTED_ABIS) {
            if(android.os.Process.is64Bit() && ("arm64-v8a".equals(arch)||"x86_64".equals(arch))) return arch;
            if(!android.os.Process.is64Bit() && "armeabi-v7a".equals(arch)) return arch;
        }
        throw new Problem("暂不支持这台设备的处理器");
    }

    private static final String VERSION="(0|[1-9][0-9]{0,7})(\\.(0|[1-9][0-9]{0,7})){2}";
    static boolean newer(String next,String installed) throws Problem {
        if(!next.matches(VERSION)||!installed.matches(VERSION)) throw new Problem("无法识别版本号");
        String[] a=next.split("\\."), b=installed.split("\\.");
        for(int i=0;i<3;i++) {
            int d=Integer.parseInt(a[i])-Integer.parseInt(b[i]);
            if(d!=0) return d>0;
        }
        return false;
    }

    static Release parse(String json,String installed,String arch) throws Problem {
        try {
            JSONObject feed=new JSONObject(json);
            if(feed.getBoolean("draft") || feed.getBoolean("prerelease")) return null;
            String tag=feed.getString("tag_name");
            if(!tag.startsWith("v")) throw new JSONException("tag");
            String version=tag.substring(1);
            if(!newer(version,installed)) return null;
            String name="Legado-plus-for-Android-"+tag+"-"+arch+".apk";
            JSONArray assets=feed.getJSONArray("assets");
            for(int i=0;i<assets.length();i++) {
                JSONObject item=assets.getJSONObject(i);
                if(!name.equals(item.getString("name"))) continue;
                String digest=item.optString("digest","");
                long size=item.getLong("size");
                if(size<=0||size>MAX_APK||!digest.matches("sha256:[0-9a-f]{64}"))
                    throw new Problem("更新包大小或校验值无效");
                String notes=feed.isNull("body")?"":feed.optString("body","").trim();
                if(notes.length()>3000) notes=notes.substring(0,3000)+"…";
                return new Release(version,notes,name,(int)size,digest.substring(7));
            }
            throw new Problem("新版尚未提供适合本机的安装包");
        } catch(JSONException e) { throw new Problem("更新信息不完整，请稍后重试"); }
    }

    private HttpURLConnection connect(String address) throws IOException {
        URL url=new URL(address);
        for(int hop=0;hop<6;hop++) {
            check();
            // Never follow a feed-supplied URL. Only permit HTTPS release redirects.
            String host=url.getHost();
            if(!"https".equals(url.getProtocol()) || url.getUserInfo()!=null ||
                    (url.getPort()!=-1 && url.getPort()!=443) ||
                    !(host.equals("api.github.com")||host.equals("github.com")||
                      host.equals("release-assets.githubusercontent.com")||
                      host.equals("objects.githubusercontent.com")||(mirror && host.equals("gh-proxy.com"))))
                throw new Problem("更新地址不可信，已停止请求");
            HttpURLConnection c=Entry.updateConnection(url);
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(10000);
            c.setReadTimeout(20000);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent","Legado-plus-for-Android");
            c.setRequestProperty("Accept-Encoding","identity");
            boolean handoff=false;
            try {
                int status=c.getResponseCode();
                if(status==200||status==404) {
                    handoff=true;
                    return c;
                }
                String location=c.getHeaderField("Location");
                if((status==301||status==302||status==303||status==307||status==308)&&location!=null)
                    url=new URL(url,location);
                else if(status==403||status==429) throw new Problem("更新服务限制了请求，请稍后重试或切换线路");
                else throw new Problem("更新服务暂不可用（HTTP "+status+"）");
            } finally { if(!handoff) c.disconnect(); }
        }
        throw new Problem("更新地址跳转过多");
    }

    Release latest() throws IOException {
        String arch=abi();
        HttpURLConnection c=connect(mirror ? MIRROR+RELEASES+"latest/download/update-"+arch+".json"
                : "https://api.github.com/repos/"+REPO+"/releases/latest");
        try {
            if(c.getResponseCode()==404) {
                if(mirror) throw new Problem("加速线路暂无更新信息，请切换到 GitHub");
                return null;
            }
            try(InputStream in=c.getInputStream()) {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                byte[] buf=new byte[8192];
                for(int n;(n=in.read(buf))!=-1;) {
                    check();
                    if(bytes.size()+n>MAX_FEED) throw new Problem("更新信息过大");
                    bytes.write(buf,0,n);
                }
                return parse(new String(bytes.toByteArray(),StandardCharsets.UTF_8),current(context),arch);
            }
        } finally { c.disconnect(); }
    }

    private void transfer(Release r,File file,Progress progress) throws IOException {
        HttpURLConnection c=connect((mirror?MIRROR:"")+RELEASES+"download/v"+r.version()+"/"+r.name());
        try {
            long length=c.getContentLengthLong();
            if(c.getResponseCode()!=200) throw new Problem("找不到安装包，请重新检查更新");
            if(length!=-1 && length!=r.size()) throw new Problem("安装包大小与发布记录不符");
            try(InputStream in=c.getInputStream(); OutputStream out=new FileOutputStream(file)) {
                byte[] buf=new byte[65536];
                int total=0,prev=-1;
                for(int n;(n=in.read(buf))!=-1;) {
                    check();
                    total+=n;
                    if(total>r.size()) throw new Problem("安装包超出预期大小");
                    out.write(buf,0,n);
                    int pct=(int)(100L*total/r.size());
                    if(pct!=prev) progress.percent(prev=pct);
                }
                if(total!=r.size()) throw new Problem("下载中断，请重新下载");
            }
        } finally { c.disconnect(); }
    }

    static File directory(Context c) { return new File(c.getCacheDir(),"updates"); }

    File download(Release r, Progress progress) throws IOException {
        File dir=directory(context);
        if(!dir.isDirectory()&&!dir.mkdirs()) throw new Problem("无法创建更新目录");
        File target=new File(dir,r.sha()+".apk");
        File[] files=dir.listFiles();
        if(files!=null) for(File f:files)
            if(!target.equals(f)&&f.lastModified()<System.currentTimeMillis()-86400000L) f.delete();
        if(target.isFile()) {
            try { verify(target,r); return target; }
            catch(Problem e) { target.delete(); }
        }
        if(dir.getUsableSpace()<r.size()*2L) throw new Problem("存储空间不足，请清理后重试");
        File temp=File.createTempFile("partial-",".apk",dir);
        try {
            transfer(r,temp,progress);
            check();
            verify(temp,r);
            check();
            if(!temp.renameTo(target)) throw new Problem("无法保存更新，请检查存储空间");
            return target;
        } finally { temp.delete(); }
    }

    @SuppressWarnings("deprecation")
    private static Signature[] signers(PackageInfo info) {
        if(Build.VERSION.SDK_INT>=28)
            return info.signingInfo==null?null:info.signingInfo.getApkContentsSigners();
        return info.signatures;
    }

    @SuppressWarnings("deprecation")
    private static long code(PackageInfo p) {
        return Build.VERSION.SDK_INT>=28?p.getLongVersionCode():p.versionCode;
    }

    private void verify(File apk,Release r) throws IOException {
        MessageDigest hash;
        try { hash=MessageDigest.getInstance("SHA-256"); }
        catch(NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
        try(InputStream in=new FileInputStream(apk)) {
            byte[] buf=new byte[65536];
            for(int n;(n=in.read(buf))!=-1;) { check(); hash.update(buf,0,n); }
        }
        StringBuilder hex=new StringBuilder();
        for(byte b:hash.digest()) hex.append(String.format(Locale.ROOT,"%02x",b&255));
        if(apk.length()!=r.size()||!r.sha().contentEquals(hex)) throw new Problem("文件校验失败，已停止安装");
        PackageManager pm=context.getPackageManager();
        int flags=Build.VERSION.SDK_INT>=28?PackageManager.GET_SIGNING_CERTIFICATES:PackageManager.GET_SIGNATURES;
        PackageInfo local;
        try { local=pm.getPackageInfo(context.getPackageName(),flags); }
        catch(PackageManager.NameNotFoundException e) { throw new Problem("无法读取当前应用签名"); }
        PackageInfo next=pm.getPackageArchiveInfo(apk.getAbsolutePath(),flags);
        if(next==null||!local.packageName.equals(next.packageName)||!r.version().equals(next.versionName)||
                code(next)<=code(local)||!newer(next.versionName,local.versionName))
            throw new Problem("应用包名或版本不匹配，已停止安装");
        Signature[] signatures=signers(local);
        if(signatures==null||signatures.length==0||!Arrays.equals(signatures,signers(next)))
            throw new Problem("应用签名不一致，已停止安装");
        if(next.applicationInfo==null||next.applicationInfo.minSdkVersion>Build.VERSION.SDK_INT)
            throw new Problem("当前系统版本不支持此更新");
        try(ZipFile zip=new ZipFile(apk)) {
            for(String part:new String[]{"reader","pages","mobi"})
                if(zip.getEntry("lib/"+abi()+"/libplus"+part+".so")==null)
                    throw new Problem("缺少适合本机的阅读组件");
        }
    }
}
