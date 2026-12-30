// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Online.Problem;

/** One interactive parser, owned by the activity. Only its initial rule can
 * define a button. Each tap resumes the process instead of rerunning requests
 * from previous steps. Neither JavaScript nor DAV sees the existing grant. */
final class FormLogin {
    private static final int FRAME=192*1024;
    private final Context app;
    private final SourceRule rule;
    private final String owner,prior;
    private volatile boolean cancelled;
    private volatile Process child;
    private volatile HttpURLConnection current;
    private DataInputStream in;
    private DataOutputStream out;
    private FormSession session,checkpoint;
    private int requests;
    private final ScriptHost libraries;
    private boolean refused;
    private String sealed,origin;
    String site() { return URI.create(origin).getAuthority(); }

    FormLogin(Context context,SourceRule rule,String owner) {
        this.app=context.getApplicationContext(); this.rule=rule;this.owner=owner;
        prior=SourceSessions.currentGrant(app,owner,rule);
        libraries=ScriptHost.libraries(app,owner,rule);
    }
    void close() {
        cancelled=true;
        HttpURLConnection open=current;
        if(open!=null) new Thread(open::disconnect,"cancel-source-login").start();
        Process p=child;
        if(p!=null && p.isAlive()) p.destroyForcibly();
    }
    private void valid() throws IOException {
        if(cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
        if(!SourceSessions.current(app,owner,rule.item.url,rule.version)
                || !Objects.equals(prior,SourceSessions.currentGrant(app,owner,rule)))
            throw new Problem("书源、账号或本机登录已变化，请重新登录");
    }
    void commit() throws IOException {
        if(sealed==null || cancelled) throw new Problem("本次登录未完成");
        SourceSessions.save(app,owner,rule,sealed,prior);
        sealed=null;
    }
    private void start() throws Exception {
        origin=SourceSessions.address(app,rule);
        String raw=rule.json();
        session=new FormSession(new JSONObject(raw).optBoolean("enabledCookieJar",true));
        child=OnlineParser.start(app);
        if(cancelled) { close(); throw new InterruptedIOException(); }
        out=new DataOutputStream(new BufferedOutputStream(child.getOutputStream()));
        in=new DataInputStream(new BufferedInputStream(child.getInputStream()));
        String device=SourceScriptState.device(app,owner,rule);
        for(String field:new String[]{ScriptHost.prefix(app)+"loginForm",raw,device,""}) OnlineParser.write(out,field);
        out.flush();
    }
    private void reply(JSONObject data) throws IOException {
        String text=data.toString();
        if(text.getBytes(UTF_8).length>FRAME) throw new Problem("登录数据过大");
        OnlineParser.write(out,text);
        out.flush();
    }
    JSONObject advance(JSONObject answer) throws Exception {
        valid();
        if(answer==null) start();
        else {
            if(answer.has("index")) { checkpoint=session.copy(); refused=false; }
            reply(answer);
        }
        for(;;) {
            int len=in.readInt();
            if(len<1 || len>FRAME) throw new IOException("frame");
            byte[] bytes=new byte[len];
            in.readFully(bytes);
            valid();
            JSONObject event=new JSONObject(new String(bytes,UTF_8));
            switch(event.getString("op")) {
                case "library":
                    byte[] lib=libraries.handle(event);
                    out.writeInt(lib.length);
                    out.write(lib);
                    out.flush();
                    break;
                case "request":
                    if(checkpoint==null || ++requests>16) throw new Problem("登录步骤超出限制");
                    JSONObject spec=event.getJSONObject("data");
                    if(spec.optBoolean("prompt")) return new JSONObject().put("op","prompt");
                    reply(fetch(spec));
                    break;
                case "form":
                    if(event.optBoolean("retry") && checkpoint!=null) session=checkpoint;
                    checkpoint=null;
                    return event;
                case "complete":
                    if(checkpoint==null || refused) throw new Problem("书源未确认登录，请检查后重试");
                    session.headers(event.getJSONObject("headers"));
                    session.confirm(origin,event.optString("opaque",""));
                    session.prepare(app,owner,rule,new URL(origin));
                    if(!session.active()) throw new Problem("书源没有返回有效的登录状态");
                    sealed=SourceSessions.seal(owner,rule,session);
                    return new JSONObject().put("op","complete");
                case "close": return event;
                case "unsupported": throw new Problem("这个按钮需要打开其他网页，暂不支持");
                case "unconfirmed": throw new Problem("书源未确认登录，请检查后重试");
                default: throw new Problem("书源登录脚本未能完成，请检查书源或重新输入");
            }
        }
    }

    private static void add(Map<String,String> fields,Object raw) throws Exception {
        if(raw==null || raw==JSONObject.NULL || raw.toString().trim().isEmpty()) return;
        JSONObject obj=raw instanceof JSONObject?(JSONObject)raw:new JSONObject(raw.toString());
        if(obj.length()>32) throw new Problem("登录请求头过多");
        for(Iterator<String> names=obj.keys();names.hasNext();) {
            String name=names.next(),value=obj.getString(name);
            FormSession.validate(name,value);
            fields.put(name,value);
        }
    }

    // No arbitrary HTTP bridge. Only a tap can start this bounded, exact-origin
    // flow. Never follow a redirect with a password, even to the same server.
    private JSONObject fetch(JSONObject spec) throws Exception {
        String kind=spec.getString("method");
        OnlineRequest.Link link=new OnlineRequest.Link(spec.getString("url"),true);
        JSONObject opts=link.options;
        String method="connect".equals(kind)?opts.optString("method","GET"):kind;
        method=method.toUpperCase(Locale.ROOT);
        if(!Arrays.asList("GET","POST","HEAD").contains(method) || opts.has("js") ||
                opts.optBoolean("webView") || opts.has("webJs")) throw new Problem("此登录请求需要网页环境");
        Charset charset=OnlineRequest.encoding(opts.optString("charset","UTF-8"));
        String raw=spec.isNull("body")?opts.optString("body",""):spec.getString("body");
        byte[] body=raw.getBytes(charset);
        if(body.length>65536 || link.address.length()>8192) throw new Problem("登录请求过大");
        Map<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.put("User-Agent","Mozilla/5.0 (Linux; Android) LegadoPlus/1.0");
        if(method.equals("POST")) headers.put("Content-Type",
                raw.trim().startsWith("{") || raw.trim().startsWith("[")?"application/json":"application/x-www-form-urlencoded");
        session.headers(spec.optJSONObject("login"));
        add(headers,opts.opt("headers"));
        add(headers,spec.opt("headers"));
        URL url=OnlineRequest.target(origin,link.address);
        OnlineRequest.Backoff backoff=new OnlineRequest.Backoff(app);
        for(int hop=0;hop<=3;hop++) {
            valid();
            if(!OnlineRequest.sameOrigin(origin,url.toString())) throw new Problem("已停止跨站登录请求");
            backoff.target(url);
            backoff.admit(app,null);
            OnlineRequest.destination(app,url);
            HttpURLConnection conn=(HttpURLConnection)url.openConnection();
            current=conn;
            try {
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(9000);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setRequestMethod(method);
                session.attach(conn,url);
                for(Map.Entry<String,String> h:headers.entrySet()) conn.setRequestProperty(h.getKey(),h.getValue());
                valid();
                backoff.admit(app,null);
                if("POST".equals(method)) {
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(body.length);
                    try(OutputStream os=conn.getOutputStream()){ os.write(body); }
                }
                int code=conn.getResponseCode();
                if(code==429) throw backoff.received(conn,null);
                session.receive(conn,url);
                if(code==301 || code==302 || code==303 || code==307 || code==308) {
                    String location=conn.getHeaderField("Location");
                    if(location==null || "POST".equals(method) && (code==307 || code==308))
                        throw new Problem("已停止重复提交登录信息");
                    url=OnlineRequest.target(url.toString(),location);
                    method="GET";
                    headers.remove("Content-Type");
                    continue;
                }
                if(code<200 || code>=300) refused=true;
                JSONObject result=OnlineRequest.responseInfo(conn,code).put("url",url.toString());
                ByteArrayOutputStream data=new ByteArrayOutputStream();
                try(InputStream stream=code>=400?conn.getErrorStream():conn.getInputStream()) {
                    if(stream!=null && !"HEAD".equals(method)) {
                        byte[] buf=new byte[8192];
                        for(int n;(n=stream.read(buf))>=0;) {
                            if(cancelled) throw new InterruptedIOException();
                            if(data.size()+n>128*1024) throw new Problem("书源登录响应过大");
                            data.write(buf,0,n);
                        }
                    }
                }
                return result.put("body",OnlineRequest.decode(data.toByteArray(),charset,conn.getContentType()));
            } finally { current=null; conn.disconnect(); }
        }
        throw new Problem("书源登录跳转次数过多");
    }
}
