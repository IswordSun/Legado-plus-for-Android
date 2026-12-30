// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;

import java.io.IOException;
import java.net.HttpCookie;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Online.Problem;

/** One exact source origin. Never import WebView cookies or send a cookie to
 * JavaScript. The only persistent value is the site's confirmed grant, sealed
 * for this DAV owner and version of this source. Form fields stay transient. */
final class FormSession {
    private static final String PREFIX="form-v1.";
    private static final int LIMIT=32768;
    private final boolean jar;
    private String origin="",opaque="";
    private final TreeMap<String,String> dynamic=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final TreeMap<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private final LinkedHashMap<String,Entry> cookies=new LinkedHashMap<>();
    private record Entry(String path,String name,String value,long expires) {}
    FormSession(boolean jar) { this.jar=jar; }

    FormSession copy() {
        FormSession other=new FormSession(jar);
        other.headers.putAll(headers);
        other.origin=origin; other.opaque=opaque;
        other.cookies.putAll(cookies);
        return other;
    }

    static boolean sealed(String value) { return value!=null && value.startsWith(PREFIX); }

    static void validate(String name,String value) throws Problem {
        String k=name.toLowerCase(Locale.ROOT);
        if(!k.matches("[a-z0-9][a-z0-9_-]{0,79}") || k.startsWith("proxy") || k.startsWith("sec-")
                || Arrays.asList("host","connection","content-length","cookie","cookie2","set-cookie",
                    "transfer-encoding","upgrade","te","trailer","expect","accept-encoding","range").contains(k)
                || value.length()>8192 || !value.matches("[\\x20-\\x7E]*"))
            throw new Problem("书源登录请求头不受支持");
    }

    void headers(JSONObject data) throws JSONException,Problem {
        headers.clear();
        if(data==null) return;
        if(data.length()>32 || data.toString().length()>LIMIT) throw new Problem("书源登录请求头过大");
        for(Iterator<String> it=data.keys();it.hasNext();) {
            String name=it.next();
            if(!(data.get(name) instanceof String)) throw new Problem("书源登录请求头无效");
            String value=data.getString(name);
            validate(name,value);
            if(headers.containsKey(name)) throw new Problem("书源登录请求头重复");
            if(!value.isEmpty()) headers.put(name,value);
        }
    }

    void confirm(String endpoint,String value) throws Problem {
        if(value.length()>8192 || !value.matches("[\\x20-\\x7E]*"))
            throw new Problem("书源返回的登录数据无效");
        origin=endpoint;
        opaque=value;
    }

    // String-valued putLoginHeader is input to the source's own HTTP header
    // builder only. Never pass it to the search template, page or variable store.
    void prepare(Context c,String owner,SourceRule rule,URL target) throws IOException {
        if(!origin.isEmpty() && !OnlineRequest.sameOrigin(origin,target.toString()))
            throw new Problem("书源登录站点已变更，请重新登录");
        if(opaque.isEmpty()) return;
        try {
            String identity=SourceScriptState.device(c,owner,rule);
            String input=new JSONObject().put("value",opaque).put("device",identity).toString();
            JSONObject result=OnlineParser.parse(c,"privateHeader",rule.json(),origin,input,
                    null,null,ScriptHost.libraries(c,owner,rule));
            FormSession validated=new FormSession(false);
            validated.headers(result.getJSONObject("headers"));
            if(validated.headers.isEmpty()) throw new JSONException("empty");
            dynamic.putAll(validated.headers);
        } catch(IOException | JSONException error) {
            throw new Problem("书源的登录请求头生成失败");
        }
    }

    private void expire() {
        long now=System.currentTimeMillis();
        cookies.values().removeIf(entry->entry.expires<=now);
    }
    boolean active() {
        expire();
        return !headers.isEmpty() || !opaque.isEmpty() || !cookies.isEmpty();
    }

    void attach(HttpURLConnection conn,URL site) {
        for(Map.Entry<String,String> h:headers.entrySet()) conn.setRequestProperty(h.getKey(),h.getValue());
        for(Map.Entry<String,String> h:dynamic.entrySet()) conn.setRequestProperty(h.getKey(),h.getValue());
        String value=matchingCookies(site);
        if(!value.isEmpty()) conn.setRequestProperty("Cookie",value);
    }

    String matchingCookies(URL site) {
        if(!jar) return "";
        expire();
        String target=site.getPath().isEmpty()?"/":site.getPath();
        List<Entry> selected=new ArrayList<>();
        for(Entry e:cookies.values()) if(target.equals(e.path) ||
                target.startsWith(e.path.endsWith("/")?e.path:e.path+"/")) selected.add(e);
        selected.sort((a,b)->Integer.compare(b.path.length(),a.path.length()));
        StringJoiner values=new StringJoiner("; ");
        for(Entry e:selected) values.add(e.name+"="+e.value);
        return values.toString();
    }

    // Narrow all cookies, including Domain cookies, to this one origin.
    boolean receive(HttpURLConnection conn,URL site) throws IOException {
        if(!jar) return false;
        boolean changed=false;
        expire();
        for(Map.Entry<String,List<String>> field:conn.getHeaderFields().entrySet()) {
            if(!"Set-Cookie".equalsIgnoreCase(field.getKey())) continue;
            for(String raw:field.getValue()) try {
                if(raw==null || raw.length()>8192 || raw.indexOf('\r')>=0 || raw.indexOf('\n')>=0) continue;
                for(HttpCookie c:HttpCookie.parse(raw)) {
                    if(c.getSecure() && !"https".equals(site.getProtocol())) continue;
                    String domain=c.getDomain(), host=site.getHost().toLowerCase(Locale.ROOT);
                    if(domain!=null) {
                        String d=domain.toLowerCase(Locale.ROOT).replaceFirst("^\\.","");
                        if(!d.equals(host) && (!d.contains(".") || !host.endsWith("."+d))) continue;
                    }
                    String name=c.getName(),path=c.getPath(),value=c.getValue();
                    if(name.startsWith("__Secure-") && !c.getSecure() ||
                            name.startsWith("__Host-") && (!c.getSecure() || domain!=null || !"/".equals(path))) continue;
                    if(path==null || !path.startsWith("/"))
                        path=site.getPath().lastIndexOf('/')<=0?"/":site.getPath().substring(0,site.getPath().lastIndexOf('/'));
                    if(value==null || value.indexOf(';')>=0 || !value.matches("[\\x20-\\x7E]*")) continue;
                    String key=path+"\n"+name;
                    long age=c.getMaxAge(),now=System.currentTimeMillis();
                    if(c.hasExpired() || age==0 || value.isEmpty()) {
                        changed|=cookies.remove(key)!=null;
                    } else {
                        long expires=age<0 || age>(Long.MAX_VALUE-now)/1000?Long.MAX_VALUE:now+age*1000;
                        Entry e=new Entry(path,name,value,expires);
                        changed|=!e.equals(cookies.put(key,e));
                    }
                    if(cookies.size()>64) throw new Problem("书源登录数据过大");
                }
            } catch(IllegalArgumentException malformed) { /* Ignore an invalid Set-Cookie only. */ }
        }
        return changed;
    }

    String seal(String ownerKey) throws Problem {
        try {
            expire();
            JSONArray list=new JSONArray();
            for(Entry e:cookies.values()) list.put(new JSONArray().put(e.path).put(e.name).put(e.value).put(e.expires));
            byte[] data=new JSONObject().put("headers",new JSONObject(headers)).put("cookies",list)
                    .put("origin",origin).put("opaque",opaque).put("jar",jar).toString().getBytes(UTF_8);
            if(data.length>LIMIT) throw new Exception();
            return PREFIX+SourceCipher.seal(ownerKey,data);
        } catch(Exception unavailable) { throw new Problem("无法安全保存本机书源登录"); }
    }
    static FormSession open(String ownerKey,String text) throws Problem {
        try {
            if(!sealed(text)) throw new IOException();
            byte[] plain=SourceCipher.open(ownerKey,text.substring(PREFIX.length()));
            JSONObject doc=new JSONObject(new String(plain,UTF_8));
            FormSession session=new FormSession(doc.getBoolean("jar"));
            session.headers(doc.getJSONObject("headers"));
            session.confirm(doc.optString("origin",""),doc.optString("opaque",""));
            JSONArray list=doc.getJSONArray("cookies");
            for(int i=0;i<list.length();i++) {
                JSONArray row=list.getJSONArray(i);
                Entry e=new Entry(row.getString(0),row.getString(1),row.getString(2),row.getLong(3));
                session.cookies.put(e.path+"\n"+e.name,e);
            }
            session.expire();
            return session;
        } catch(Exception unavailable) { throw new Problem("本机书源登录不可用，请重新登录"); }
    }
}
