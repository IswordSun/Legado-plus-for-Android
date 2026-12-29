// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.WebViewFeature;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.*;
import java.util.concurrent.*;
import org.legado.plus.Online.Problem;

/** Reader-only profiles. The rule, DAV documents and assistant never receive session data. */
final class SourceSessions {
    private static final String PREFIX="reader_";
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("reader-source-profiles",Context.MODE_PRIVATE);
    }
    // The rule digest includes its original source URL and parser instructions.
    private static String key(String owner,SourceRule rule) { return key(owner,rule.item); }
    private static String key(String owner,Sources.Item item) { return owner+"."+item.version; }
    static boolean saved(Context c,String owner,Sources.Item item) {
        return item.loginHost!=null && prefs(c).contains(key(owner,item));
    }
    static String address(Context c,SourceRule rule) throws Problem {
        String value=rule.loginUrl();
        if(!(value.startsWith("/") || value.startsWith("./") || value.startsWith("https://")
                || value.startsWith("http://")) || value.contains("{{") || value.contains("@js:"))
            throw new Problem("这个书源使用自定义登录脚本。手机目前支持通过书源网站直接登录。");
        try {
            URI origin=new URI(rule.item.url);
            URI uri=origin.resolve(new URI(value));
            if(uri.getHost()!=null && origin.getHost()!=null && uri.getUserInfo()==null &&
                    OnlineRequest.sameOrigin(origin.toString(),uri.toString()) &&
                    ("https".equals(uri.getScheme()) || ("org.legado.plus.lab".equals(c.getPackageName())
                    && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort()>1024)))
                return uri.toASCIIString();
        } catch(Exception invalid) { /* No fallback to a guessed page or script. */ }
        throw new Problem("请使用与书源网址同站的 HTTPS 登录页，暂不支持跨站授权。");
    }

    static final class LoginRequired extends Problem {
        final String owner,url,version;
        LoginRequired(String owner,String url,String version) {
            super("请在手机上登录此书源后继续");
            this.owner=owner; this.url=url; this.version=version;
        }
        boolean current(Context c) {
            return SourceSessions.current(c,owner,url,version);
        }
    }

    static boolean current(Context c,String owner,String url,String version) {
        if(!DavAccount.get(c).id.equals(owner)) return false;
        try {
            SourceRule rule=Sources.load(c).rules.get(url);
            return rule!=null && rule.item.enabled && rule.version.equals(version);
        } catch(IOException unavailable) { return false; }
    }

    // A redirect can identify a configured login page, never provide its destination.
    static LoginRequired challenge(Context c,String owner,SourceRule rule,URL request,URL redirect) {
        if(rule==null || !rule.item.enabled || rule.item.loginHost==null) return null;
        try {
            if(!OnlineRequest.sameOrigin(rule.item.url,request.toString())) return null;
            URL login=new URL(address(c,rule));
            if(redirect!=null && (login.getPath().length()<2 ||
                    !OnlineRequest.sameOrigin(rule.item.url,redirect.toString()) ||
                    !login.getPath().equals(redirect.getPath()) ||
                    login.getQuery()!=null && !login.getQuery().equals(redirect.getQuery()))) return null;
            return new LoginRequired(owner,rule.item.url,rule.version);
        } catch(IOException unsupported) { return null; }
    }

    static boolean supported() {
        return Build.VERSION.SDK_INT>=28 && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
    }
    // WebView profiles can be opened or destroyed only on the main thread.
    static String newProfile(Context c) {
        ProfileStore store=ProfileStore.getInstance();
        // Also discard an unfinished attempt left by a process death.
        Collection<?> live=prefs(c).getAll().values();
        for(String id:store.getAllProfileNames()) {
            if(id.startsWith(PREFIX) && !live.contains(id)) {
                try { store.deleteProfile(id); } catch(IllegalStateException stillLoaded) { /* next launch */ }
            }
        }
        return PREFIX+UUID.randomUUID().toString().replace("-","");
    }
    static void discard(String profile) {
        if(profile==null) return;
        MAIN.post(()->{
            try {
                if(!supported()) return;
                ProfileStore store=ProfileStore.getInstance();
                try { store.deleteProfile(profile); }
                catch(IllegalStateException loaded) {
                    Profile old=store.getProfile(profile);
                    if(old!=null) {
                        old.getCookieManager().removeAllCookies(null);
                        old.getWebStorage().deleteAllData();
                    }
                }
            } catch(RuntimeException unavailable) { /* The profile is already unlinked. */ }
        });
    }
    static void save(Context c,String owner,SourceRule rule,String profile) throws IOException {
        synchronized(Sources.class) {
            SourceRule current=Sources.load(c).rules.get(rule.item.url);
            // Keep the owner check and profile switch together. Match BookLink's lock order.
            synchronized(DavAccount.class) {
                if(!owner.equals(DavAccount.get(c).id) || current==null || !current.item.enabled ||
                        !current.version.equals(rule.version)) throw new Problem("书源或账号已变化，请重新登录");
                String key=key(owner,rule);
                String prior=prefs(c).getString(key,null);
                prefs(c).edit().putString(key,profile).apply();
                discard(prior);
            }
        }
    }
    static void clear(Context c,String owner,SourceRule rule) {
        String key=key(owner,rule);
        String prior=prefs(c).getString(key,null);
        prefs(c).edit().remove(key).apply();
        discard(prior);
    }
    static void prune(Context c,String owner,Collection<SourceRule> rules) {
        Map<String,?> entries=prefs(c).getAll();
        if(entries.isEmpty()) return;
        Set<String> live=new HashSet<>();
        for(SourceRule rule:rules) live.add(key(owner,rule));
        for(String key:entries.keySet()) if(key.startsWith(owner+".") && !live.contains(key)) {
            prefs(c).edit().remove(key).apply();
            discard((String)entries.get(key));
        }
    }

    private final SharedPreferences state;
    private final String key,id;
    private final CookieManager cookies;
    private SourceSessions(SharedPreferences state,String key,String id,CookieManager cookies) {
        this.state=state; this.key=key; this.id=id; this.cookies=cookies;
    }
    static SourceSessions forRequest(Context c,String owner,SourceRule rule,URL url) throws IOException {
        if(rule.item.loginHost==null || !rule.item.enabled) return null;
        SharedPreferences state=prefs(c);
        String key=key(owner,rule);
        String id=state.getString(key,null);
        if(id==null || !OnlineRequest.sameOrigin(rule.item.url,url.toString())) return null;
        return openProfile(state,key,id);
    }

    // Only the currently configured local WebView can authorize a site download.
    static SourceSessions forCatalog(SharedPreferences state,String key,String origin,String profile,URL url)
            throws IOException {
        if(!origin.equals(state.getString(key,null)) || !profile.equals(state.getString(key+".profile",null)))
            throw new Problem("站点配置已变化，请重新打开");
        if(!OnlineRequest.sameOrigin(origin,url.toString())) return null;
        return openProfile(state,key+".profile",profile);
    }

    private static SourceSessions openProfile(SharedPreferences state,String key,String id) throws Problem {
        FutureTask<CookieManager> open=new FutureTask<>(()->{
            if(!supported()) return null;
            Profile p=ProfileStore.getInstance().getProfile(id);
            return p==null?null:p.getCookieManager();
        });
        if(Looper.myLooper()==Looper.getMainLooper()) open.run(); else MAIN.post(open);
        try {
            CookieManager cookies=open.get(5,TimeUnit.SECONDS);
            if(cookies!=null) return new SourceSessions(state,key,id,cookies);
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        catch(ExecutionException | TimeoutException webview) { open.cancel(false); }
        throw new Problem("无法读取本机登录，请更新系统 WebView 或重新登录");
    }
    void attach(HttpURLConnection conn) throws Problem {
        if(!id.equals(state.getString(key,null))) throw new Problem("本机登录已变化，请重试");
        String value=cookies.getCookie(conn.getURL().toString());
        if(value!=null && !value.isEmpty() && !value.contains("\r") && !value.contains("\n"))
            conn.setRequestProperty("Cookie",value);
    }
    void receive(HttpURLConnection conn) {
        if(!id.equals(state.getString(key,null))) return;
        for(Map.Entry<String,List<String>> entry:conn.getHeaderFields().entrySet())
            if("Set-Cookie".equalsIgnoreCase(entry.getKey()))
                for(String cookie:entry.getValue()) cookies.setCookie(conn.getURL().toString(),cookie);
    }
}
