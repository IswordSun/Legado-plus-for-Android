// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.webkit.CookieManager;
import java.io.*;
import java.net.*;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** The source owns the code exchange. Each provider uses a temporary,
 * independent browser profile. Only the reader's own profile can be kept. */
final class WebAuthorization {
    private final Context app;
    private final SourceRule rule;
    private final String owner;
    private final ArrayList<String> providers=new ArrayList<>();
    private final Map<String,String> temporary=new HashMap<>();
    final String start,check;
    private final String callback;
    private String pending;
    private int hops;
    private volatile boolean returned;

    private JSONObject validate(String link,JSONObject operation) throws IOException {
        return OnlineParser.parse(app,"webAuthorization",rule.json(),link,operation.toString(),
                null,null,ScriptHost.libraries(app,owner,rule));
    }

    WebAuthorization(Context c,String owner,SourceRule rule) throws IOException,JSONException {
        this.app=c.getApplicationContext();
        this.rule=rule;
        this.owner=owner;
        JSONObject spec=validate("",new JSONObject().put("action","plan"));
        start=spec.getString("start");
        check=spec.getString("check");
        callback=spec.getString("callback");
        JSONArray hosts=spec.getJSONArray("providers");
        for(int i=0;i<hosts.length();i++) providers.add(hosts.getString(i));
    }

    private String provider(String link) throws IOException {
        for(String site:providers) if(OnlineRequest.sameOrigin(site,link)) return site;
        throw new IOException("undeclared provider");
    }

    boolean isCallback(String link) throws IOException {
        return OnlineRequest.sameOrigin(start,link) && new URL(callback).getPath().equals(new URL(link).getPath());
    }
    boolean returned() { return returned; }

    // Runs off the UI thread, with navigation frozen. Do not carry a POST,
    // custom headers, referrer or cookies to the next origin.
    void change(String from,String link) throws IOException,JSONException {
        if(++hops>8 || returned || link.length()>4096) throw new IOException();
        URL next=OnlineRequest.target("",link);
        if(next.getRef()!=null) throw new IOException();
        if(OnlineRequest.sameOrigin(start,from)) {
            provider(link);
            if(pending!=null) throw new IOException();
            pending=validate(link,new JSONObject().put("action","begin")).getString("state");
        } else if(OnlineRequest.sameOrigin(start,link)) {
            if(pending==null || !validate(link,new JSONObject().put("action","callback")
                    .put("state",pending)).optBoolean("valid")) throw new IOException();
            pending=null;
            returned=true;
        } else {
            provider(link);
            if(pending==null) throw new IOException();
        }
        OnlineRequest.destination(app,next);
    }

    String browser(String link,String reader) throws IOException {
        if(OnlineRequest.sameOrigin(start,link)) return reader;
        String site=provider(link);
        if(!temporary.containsKey(site)) temporary.put(site,SourceSessions.temporaryProfile());
        return temporary.get(site);
    }

    void discardProviders() {
        for(String profile:temporary.values()) SourceSessions.discard(profile);
        temporary.clear();
    }

    boolean verify(CookieManager reader) throws IOException,JSONException {
        return returned && confirm(reader,null,null);
    }

    // A read may revisit only the source's original, declared status URL.
    // A provider window, the callback and the login page stay interactive.
    boolean recheck(CookieManager reader,URL request,OnlineRequest.Backoff backoff,
                    OnlineRequest.Transfer transfer) throws IOException,JSONException {
        if(!OnlineRequest.sameOrigin(request.toString(),check)) return false;
        for(String link:new String[]{start,callback,check})
            if(request.getPath().equals(new URL(link).getPath())) return false;
        return confirm(reader,backoff,transfer);
    }

    private boolean confirm(CookieManager reader,OnlineRequest.Backoff backoff,
                            OnlineRequest.Transfer transfer) throws IOException,JSONException {
        OnlineRequest.check();
        URL url=OnlineRequest.target("",check);
        OnlineRequest.destination(app,url);
        String value=reader.getCookie(check);
        if(value==null || value.isEmpty() || value.length()>16384 || value.contains("\r") || value.contains("\n"))
            return false;
        HttpURLConnection conn=(HttpURLConnection)url.openConnection();
        try {
            if(transfer!=null) transfer.begin(conn);
            if(backoff!=null) {
                backoff.target(url);
                backoff.admit(app,transfer);
            }
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept","application/json");
            conn.setRequestProperty("Cookie",value);
            int code=conn.getResponseCode();
            if(code==401) return false;
            if(code==429 && backoff!=null) throw backoff.received(conn,transfer);
            if(code!=200 || conn.getHeaderField("Content-Range")!=null ||
                    conn.getContentLengthLong()>8192) throw new IOException("source status unavailable");
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            try(InputStream in=conn.getInputStream()) {
                byte[] buffer=new byte[1024];
                for(int n;(n=in.read(buffer))>=0;) {
                    if(data.size()+n>8192) throw new IOException("source status too large");
                    data.write(buffer,0,n);
                }
            }
            if(conn.getContentLengthLong()>=0 && conn.getContentLengthLong()!=data.size())
                throw new IOException("incomplete source status");
            JSONObject answer=validate(check,new JSONObject().put("action","check")
                    .put("status",new String(data.toByteArray(),UTF_8)));
            if(answer.isNull("valid")) throw new IOException("invalid source status");
            if(!answer.getBoolean("valid")) return false;
            OnlineRequest.check();
            for(Map.Entry<String,List<String>> h:conn.getHeaderFields().entrySet()) {
                if("Set-Cookie".equalsIgnoreCase(h.getKey()))
                    for(String updated:h.getValue()) reader.setCookie(check,updated);
            }
            return !android.text.TextUtils.isEmpty(reader.getCookie(check));
        } finally {
            if(transfer!=null) transfer.end(conn);
            conn.disconnect();
        }
    }
}
