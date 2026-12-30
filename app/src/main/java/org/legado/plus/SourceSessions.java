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
    // Some native rules use a stable logical name instead of a URL. Resolve
    // the rule's own host in a clean parser, before accepting any user input.
    static String origin(Context c,SourceRule rule) throws Problem {
        String id=rule.item.url;
        if(id.startsWith("https://") || id.startsWith("http://")) return id;
        if(rule.scriptOrigin!=null) return rule.scriptOrigin;
        if(!rule.formLogin() || Looper.myLooper()==Looper.getMainLooper())
            throw new Problem("书源未指定登录站点");
        try {
            String device=SourceScriptState.device(c,DavAccount.get(c).id,rule);
            String value=OnlineParser.parse(c,"sourceHost",rule.json(),id,device,null,null,
                    ScriptHost.libraries(c,DavAccount.get(c).id,rule)).optString("origin");
            URL url=OnlineRequest.target("",value);
            String base=url.getProtocol()+"://"+url.getAuthority();
            synchronized(rule) {
                if(rule.scriptOrigin==null) rule.scriptOrigin=base;
                return rule.scriptOrigin;
            }
        } catch(IOException invalid) { throw new Problem("无法确定书源的登录站点"); }
    }

    static String address(Context c,SourceRule rule) throws Problem {
        String base=origin(c,rule);
        String value=rule.formLogin()?base:rule.loginUrl();
        if(!(value.startsWith("/") || value.startsWith("./") || value.startsWith("https://")
                || value.startsWith("http://")) || value.contains("{{") || value.contains("@js:"))
            throw new Problem("此书源没有提供可用的本机登录地址或表单。");
        try {
            URI origin=new URI(base);
            URI uri=origin.resolve(new URI(value));
            if(uri.getHost()!=null && origin.getHost()!=null && uri.getUserInfo()==null &&
                    OnlineRequest.sameOrigin(origin.toString(),uri.toString()) &&
                    ("https".equals(uri.getScheme()) || ("org.legado.plus.lab".equals(c.getPackageName())
                    && "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort()>1024)))
                return uri.toASCIIString();
        } catch(Exception invalid) { /* No fallback to a guessed page or script. */ }
        throw new Problem("请使用与书源网址同站的 HTTPS 登录入口。");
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
            if(!OnlineRequest.sameOrigin(origin(c,rule),request.toString())) return null;
            URL login=new URL(address(c,rule));
            if(redirect!=null && (rule.formLogin() || login.getPath().length()<2 ||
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
        return temporaryProfile();
    }
    static String temporaryProfile() {
        return PREFIX+UUID.randomUUID().toString().replace("-","");
    }
    static void discard(String profile) {
        if(profile==null || FormSession.sealed(profile)) return;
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
    // An in-flight parse belongs to one local login, not to particular cookie
    // bytes. A legitimate Set-Cookie rotation must not look like an account switch.
    private static final Map<String,Object> generations=new HashMap<>();
    static synchronized Object generation(Context c,String owner,SourceRule rule) {
        String key=key(owner,rule);
        return prefs(c).contains(key)?generations.computeIfAbsent(key,k->new Object()):null;
    }
    static String currentGrant(Context c,String owner,SourceRule rule) {
        return prefs(c).getString(key(owner,rule),null);
    }
    static String seal(String owner,SourceRule rule,FormSession session) throws Problem {
        return session.seal(key(owner,rule));
    }
    static void save(Context c,String owner,SourceRule rule,String profile,String expected) throws IOException {
        synchronized(Sources.class) {
            SourceRule current=Sources.load(c).rules.get(rule.item.url);
            // Keep the owner check and profile switch together. Match BookLink's lock order.
            synchronized(DavAccount.class) {
                if(!owner.equals(DavAccount.get(c).id) || current==null || !current.item.enabled ||
                        !current.version.equals(rule.version)) throw new Problem("书源或账号已变化，请重新登录");
                String key=key(owner,rule);
                synchronized(SourceSessions.class) {
                    String prior=prefs(c).getString(key,null);
                    if(!Objects.equals(prior,expected))
                        throw new Problem("本机登录已变化，请重新登录");
                    SourceScriptState.clear(c,key);
                    generations.remove(key);
                    prefs(c).edit().putString(key,profile).apply();
                    discard(prior);
                }
            }
        }
    }
    static synchronized void clear(Context c,String owner,SourceRule rule) {
        remove(c,owner,rule,false);
    }
    // Caller holds the class lock. Expiration runs on the network worker.
    // Persist the removal before reporting a challenge: the process may
    // stop immediately afterwards. Manual UI actions stay asynchronous.
    private static boolean remove(Context c,String owner,SourceRule rule,boolean durable) {
        String key=key(owner,rule);
        String prior=prefs(c).getString(key,null);
        SourceScriptState.clear(c,key);
        generations.remove(key);
        SharedPreferences.Editor removal=prefs(c).edit().remove(key);
        boolean saved=true;
        if(durable) saved=removal.commit();
        else removal.apply();
        discard(prior);
        return saved;
    }
    static synchronized void prune(Context c,String owner,Collection<SourceRule> rules) {
        Map<String,?> entries=prefs(c).getAll();
        Set<String> live=new HashSet<>();
        for(SourceRule rule:rules) live.add(key(owner,rule));
        SourceScriptState.prune(c,owner,live);
        generations.keySet().removeIf(k->k.startsWith(owner+".") && !live.contains(k));
        for(String key:entries.keySet()) if(key.startsWith(owner+".") && !live.contains(key)) {
            prefs(c).edit().remove(key).apply();
            discard((String)entries.get(key));
        }
    }

    private final SharedPreferences state;
    private final String key;
    private String id;
    private FormSession form;
    private final CookieManager cookies;
    private SourceSessions(SharedPreferences state,String key,String id,CookieManager cookies) {
        this.state=state; this.key=key; this.id=id; this.cookies=cookies;
    }
    static SourceSessions forRequest(Context c,String owner,SourceRule rule,URL url) throws IOException {
        if(rule.item.loginHost==null || !rule.item.enabled) return null;
        SharedPreferences state=prefs(c);
        String key=key(owner,rule);
        String id=state.getString(key,null);
        if(id==null || !OnlineRequest.sameOrigin(origin(c,rule),url.toString())) return null;
        if(FormSession.sealed(id)) {
            SourceSessions session=new SourceSessions(state,key,id,null);
            session.form=FormSession.open(key,id);
            session.form.prepare(c,owner,rule,url);
            return session;
        }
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
        if(id==null || !id.equals(state.getString(key,null))) throw new Problem("本机登录已变化，请重试");
        if(form!=null) {
            form.attach(conn,conn.getURL());
            return;
        }
        String value=cookies.getCookie(conn.getURL().toString());
        if(value!=null && !value.isEmpty() && !value.contains("\r") && !value.contains("\n"))
            conn.setRequestProperty("Cookie",value);
    }
    private boolean active(Context c,String owner,SourceRule rule) {
        return id!=null && id.equals(state.getString(key,null)) && current(c,owner,rule.item.url,rule.version);
    }

    // Compare only cookies applicable to this same GET, never expose them to
    // rule JS. A new preference, removal, or unchanged cookie is not renewal.
    private static boolean replaced(String prior,String next) {
        if(prior==null || next==null || prior.equals(next)) return false;
        Map<String,String> sent=new HashMap<>();
        for(String pair:prior.split(";")) {
            int sep=pair.indexOf('=');
            if(sep>0 && sep+1<pair.length()) sent.put(pair.substring(0,sep).trim(),pair.substring(sep+1));
        }
        for(String pair:next.split(";")) {
            int sep=pair.indexOf('=');
            if(sep<1 || sep+1==pair.length()) continue;
            String old=sent.get(pair.substring(0,sep).trim());
            if(old!=null && !old.equals(pair.substring(sep+1))) return true;
        }
        return false;
    }

    boolean recover(Context c,String owner,SourceRule rule,URL url,String sent,OnlineRequest.Backoff backoff,
                    OnlineRequest.Transfer transfer) throws IOException {
        Object gate=generation(c,owner,rule);
        if(gate==null) return false;
        synchronized(gate) {
            OnlineRequest.check();
            if(!active(c,owner,rule)) return false;
            try {
                if(rule.webAuthorization) {
                    if(cookies==null) return false;
                    if(!new WebAuthorization(c,owner,rule).recheck(cookies,url,backoff,transfer)) {
                        if(active(c,owner,rule) && gate==generation(c,owner,rule)) expire(c,owner,rule);
                        return false;
                    }
                } else {
                    String next=form==null?cookies.getCookie(url.toString()):form.matchingCookies(url);
                    if(!replaced(sent,next)) return false;
                }
            } catch(Problem known) { throw known; }
            catch(IOException | org.json.JSONException unavailable) {
                OnlineRequest.check();
                throw new Problem("暂时无法确认登录状态，请稍后重试");
            }
            return gate==generation(c,owner,rule) && active(c,owner,rule);
        }
    }

    void expire(Context c,String owner,SourceRule rule) throws Problem {
        synchronized(SourceSessions.class) {
            if(id!=null && id.equals(state.getString(key,null)) && !remove(c,owner,rule,true))
                throw new Problem("登录已失效，未能保存状态，请检查本机存储空间");
        }
    }

    void receive(HttpURLConnection conn) throws IOException {
        if(id==null || !id.equals(state.getString(key,null))) return;
        if(form!=null) {
            if(!form.receive(conn,conn.getURL())) return;
            String next=form.active()?form.seal(key):null;
            synchronized(SourceSessions.class) {
                if(id==null || !id.equals(state.getString(key,null))) return;
                if(next==null) generations.remove(key);
                state.edit().putString(key,next).apply();
                id=next;
            }
            return;
        }
        for(Map.Entry<String,List<String>> entry:conn.getHeaderFields().entrySet())
            if("Set-Cookie".equalsIgnoreCase(entry.getKey()))
                for(String cookie:entry.getValue()) cookies.setCookie(conn.getURL().toString(),cookie);
    }
}
