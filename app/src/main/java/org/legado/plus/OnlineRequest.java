// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Online.Problem;

/** One source request. DAV credentials and assistant cookies never enter this client. */
final class OnlineRequest {
    private static final int MAX_RESPONSE=8*1024*1024;
    private static final Pattern OPTIONS=Pattern.compile(",\\s*(?=\\{(?!\\{))");
    private static final Pattern CHARSET=Pattern.compile("(?i)charset\\s*=\\s*['\"]?([a-zA-Z0-9._-]+)");
    private static final Pattern VARIABLE=Pattern.compile("\\{\\{\\s*(key|page|searchKey|searchPage)\\s*\\}\\}");
    private static final Set<String> HEADERS=new HashSet<>(Arrays.asList(
            "user-agent","accept","accept-language","content-type","referer","origin","x-requested-with","range"));
    final String url,body;
    private OnlineRequest(String url,String body) { this.url=url; this.body=body; }

    // Download workers and link previews each own their connections. Cancelling
    // one must never disconnect a reader, search, DAV or another preview.
    static final ThreadLocal<Transfer> background=new ThreadLocal<>();
    private static final AtomicInteger foreground=new AtomicInteger();
    private static final ExecutorService abort=Executors.newSingleThreadExecutor();
    static final class Transfer {
        interface Guard { void validate() throws IOException; }
        private final Guard guard;
        Problem refusal;
        final boolean linkPreview;
        Transfer(Guard guard) { this(guard,false); }
        Transfer(Guard guard,boolean linkPreview) { this.guard=guard;this.linkPreview=linkPreview; }
        private volatile boolean cancelled;
        private volatile HttpURLConnection connection;
        private long next;
        private int outages;
        // Reading a cached chapter is not proof of connectivity. Count actual
        // transport failures even when a missing picture is non-fatal to prose.
        void unavailable() {
            if(++outages>=3 && refusal==null)
                refusal=new Problem("连续 3 次连接失败，请检查网络或书源后重试");
        }
        void cancel() {
            cancelled=true;
            HttpURLConnection conn=connection;
            if(conn!=null) abort.execute(conn::disconnect);
        }
        void begin(HttpURLConnection conn) throws IOException {
            if(refusal!=null) throw refusal;
            connection=conn;
            check();
            while(!linkPreview && (foreground.get()>0 || android.os.SystemClock.elapsedRealtime()<next)) {
                try { Thread.sleep(50); }
                catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("已取消");
                }
                check();
            }
            guard.validate();
            check();
            next=android.os.SystemClock.elapsedRealtime()+200;
        }
    }
    static void check() throws InterruptedIOException {
        Transfer transfer=background.get();
        if(Thread.currentThread().isInterrupted() || transfer!=null && transfer.cancelled)
            throw new InterruptedIOException("已取消");
    }
    static boolean paged(String value) {
        return value.matches("(?s).*\\{\\{\\s*(?:page|searchPage)\\s*\\}\\}.*") || value.contains("searchPage");
    }
    private static String expand(String raw,String key,int page,Charset charset,boolean json) throws IOException {
        String word=json?Wire.quote(key):URLEncoder.encode(key,charset.name()).replace("+","%20");
        if(json) word=word.substring(1,word.length()-1);
        String number=Integer.toString(page);
        Matcher m=VARIABLE.matcher(raw);
        StringBuffer next=new StringBuffer();
        while(m.find()) {
            boolean keyword=m.group(1).toLowerCase(Locale.ROOT).endsWith("key");
            m.appendReplacement(next,Matcher.quoteReplacement(keyword?word:number));
        }
        m.appendTail(next);
        String value=next.toString();
        if(value.contains("{{") || value.contains("<js>") || value.contains("@js:"))
            throw new Problem("这个书源需要脚本生成请求，暂不支持");
        return value;
    }
    private static URL target(String base,String link) throws IOException {
        try {
            String value=link.trim().replace(" ","%20");
            if(value.isEmpty() || value.indexOf('\\')>=0 || value.indexOf('\r')>=0 || value.indexOf('\n')>=0)
                throw new MalformedURLException();
            // A query-only reference retains the response path (java.net.URL
            // otherwise treats it as a directory on some Android releases).
            URL u;
            if(value.regionMatches(true,0,"https://",0,8) || value.regionMatches(true,0,"http://",0,7)) {
                u=new URL(value);
            } else {
                URL root=new URL(base);
                if(value.startsWith("?")) value=root.getPath()+value;
                u=new URL(root,value);
            }
            if(!"https".equals(u.getProtocol()) && !"http".equals(u.getProtocol()) ||
                    u.getHost().isEmpty() || u.getUserInfo()!=null || u.getPort()>65535 || u.getPort()==0)
                throw new MalformedURLException();
            return u;
        } catch(MalformedURLException invalid) { throw new Problem("书源返回的链接无效"); }
    }
    static String resolve(String base,String link) throws IOException {
        Matcher m=OPTIONS.matcher(link);
        String value=m.find()?target(base,link.substring(0,m.start())).toString()+link.substring(m.start())
                :target(base,link).toString();
        if(value.getBytes(UTF_8).length>=4096) throw new Problem("书源链接过长");
        return value;
    }
    static boolean sameOrigin(String a,String b) throws IOException {
        URL first=target(a,a), second=target(a,b);
        return first.getProtocol().equals(second.getProtocol()) &&
                first.getHost().equalsIgnoreCase(second.getHost()) &&
                (first.getPort()<0?first.getDefaultPort():first.getPort())==
                (second.getPort()<0?second.getDefaultPort():second.getPort());
    }
    // Store only opaque account-scoped keys and absolute deadlines. A request
    // for a cached chapter/picture never reaches this network-only gate.
    private static final class Backoff {
        private static final long DEFAULT_MS=30_000L;
        private final SharedPreferences deadlines;
        private final String owner;
        private final List<String> redirects=new ArrayList<>();
        private String origin,entry;

        Backoff(Context c) {
            owner=DavAccount.get(c).id;
            deadlines=c.getSharedPreferences("source-retry-v1",0);
        }

        void target(URL url) {
            if(entry!=null) redirects.add(entry);
            int port=url.getPort()<0?url.getDefaultPort():url.getPort();
            origin=Wire.digest(owner+"\n"+url.getProtocol()+"://"+url.getHost().toLowerCase(Locale.ROOT)+":"+port);
            entry=Wire.digest(origin+"\n"+url.getFile());
        }

        int remaining() {
            long until=Math.max(deadlines.getLong(origin,0),deadlines.getLong(entry,0));
            long now=System.currentTimeMillis();
            return until<=now?0:(int)Math.min(Integer.MAX_VALUE,1+(until-now-1)/1000);
        }

        void admit(Context c,Transfer transfer) throws Problem {
            if(!owner.equals(DavAccount.get(c).id)) throw new Problem("账号已更改，请重试");
            int seconds=remaining();
            if(seconds>0) throw refusal(transfer,seconds);
        }

        private static Problem refusal(Transfer transfer,int seconds) {
            Problem error=new Problem(seconds>0?"书源限制了请求频率，请在 "+seconds+" 秒后重试":
                    "书源限制了请求频率，请稍后重试");
            if(transfer!=null) transfer.refusal=error;
            return error;
        }

        private static long delay(HttpURLConnection conn,long now) {
            String raw=conn.getHeaderField("Retry-After");
            if(raw==null || raw.length()>96) return DEFAULT_MS;
            String value=raw.trim();
            if(value.matches("[0-9]+")) {
                try { return Integer.parseInt(value)*1000L; }
                catch(NumberFormatException overflow) { return DEFAULT_MS; }
            }
            // HTTP-date also permits the older RFC 850 and asctime forms.
            // Parse the entire field: permissive prefix parsing would accept junk.
            for(String pattern:new String[]{"EEE, dd MMM yyyy HH:mm:ss 'GMT'",
                    "EEEE, dd-MMM-yy HH:mm:ss 'GMT'","EEE MMM d HH:mm:ss yyyy"}) {
                java.text.SimpleDateFormat date=new java.text.SimpleDateFormat(pattern,Locale.US);
                date.setLenient(false);
                date.setTimeZone(TimeZone.getTimeZone("GMT"));
                java.text.ParsePosition at=new java.text.ParsePosition(0);
                Date retry=date.parse(value,at);
                if(retry!=null && at.getIndex()==value.length()) {
                    long base=conn.getHeaderFieldDate("Date",now);
                    return Math.min(Integer.MAX_VALUE*1000L,Math.max(0L,retry.getTime()-base));
                }
            }
            return DEFAULT_MS;
        }

        Problem received(HttpURLConnection conn,Transfer transfer) {
            long now=System.currentTimeMillis(),until=now+delay(conn,now);
            synchronized(Backoff.class) {
                SharedPreferences.Editor edit=deadlines.edit();
                for(Map.Entry<String,?> old:deadlines.getAll().entrySet())
                    if((Long)old.getValue()<=now) edit.remove(old.getKey());
                // A redirect to a rate-limited service suppresses that exact
                // entry point, not every other service on the original host.
                redirects.add(origin);
                for(String key:redirects) if(until>now && until>deadlines.getLong(key,0))
                    edit.putLong(key,until);
                edit.apply();
            }
            return refusal(transfer,remaining());
        }
    }

    static int retrySeconds(Context c,String address) {
        if(address==null || address.isEmpty()) return 0;
        try {
            Matcher options=OPTIONS.matcher(address);
            URL url=target("",options.find()?address.substring(0,options.start()):address);
            Backoff backoff=new Backoff(c);
            backoff.target(url);
            return backoff.remaining();
        } catch(IOException malformed) { return 0; }
    }

    // Imported rules can come from another device. In particular, never let a
    // link in a remote catalogue use the phone to query the local network.
    static void destination(Context c,URL u) throws IOException {
        if(c.getPackageName().equals("org.legado.plus.lab")) {
            if(u.getHost().equals("127.0.0.1") && u.getPort()>1024) return;
            throw new Problem("测试版仅允许本机样站");
        }
        if(!u.getProtocol().equals("https")) throw new Problem("请使用 HTTPS 书源");
        for(InetAddress address:InetAddress.getAllByName(u.getHost())) {
            byte[] bytes=address.getAddress();
            if(address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                    || address.isAnyLocalAddress() || address.isMulticastAddress()
                    || (bytes.length==16 && (bytes[0]&254)==252)
                    || (bytes.length==4 && (bytes[0]==0 || bytes[0]==100 && (bytes[1]&192)==64)))
                throw new Problem("请使用公网书源");
        }
    }
    private static Charset encoding(String name) throws IOException {
        try {
            return Charset.forName(name.equalsIgnoreCase("gb2312") || name.equalsIgnoreCase("gbk")?"GB18030":name);
        } catch(IllegalArgumentException bad) { throw new Problem("书源指定的文字编码不受支持"); }
    }
    private static final Pattern CONTENT_RANGE=Pattern.compile("(?i)bytes[ \\t]+([0-9]+)-([0-9]+)/([0-9]+)");
    private static final Pattern REQUEST_RANGE=Pattern.compile("(?i)bytes=([0-9]*)-([0-9]*)");

    private static Problem partial() { return new Problem("书源响应不完整，请稍后重试"); }

    // A truncated TOC can still be syntactically valid. Validate bytes before
    // the parser sees them, including Content-Range on an unexpected HTTP 200.
    private static long expectedBytes(HttpURLConnection c,int code,String requested) throws IOException {
        long length=c.getContentLengthLong();
        String range=c.getHeaderField("Content-Range");
        if(range==null && code!=206) return length;
        if(range==null || range.length()>128) throw partial();
        int fields=0;
        for(Map.Entry<String,List<String>> entry:c.getHeaderFields().entrySet())
            if("Content-Range".equalsIgnoreCase(entry.getKey())) fields+=entry.getValue().size();
        Matcher m=CONTENT_RANGE.matcher(range.trim());
        if(fields!=1 || !m.matches()) throw partial();
        try {
            long first=Long.parseLong(m.group(1)),last=Long.parseLong(m.group(2)),size=Long.parseLong(m.group(3));
            if(first>last || last>=size || length>=0 && length!=last-first+1) throw partial();
            if(code!=206 || requested==null) {
                if(first==0 && last==size-1) return size;
                throw partial();
            }
            Matcher req=REQUEST_RANGE.matcher(requested);
            if(!req.matches()) throw partial();
            long start=req.group(1).isEmpty()?Math.max(0,size-Long.parseLong(req.group(2))):Long.parseLong(req.group(1));
            long end=req.group(1).isEmpty() || req.group(2).isEmpty()?size-1:Math.min(size-1,Long.parseLong(req.group(2)));
            if(first!=start || last!=end) throw partial();
            return last-first+1;
        } catch(NumberFormatException bad) { throw partial(); }
    }

    private static void readInto(HttpURLConnection c,long expected,ByteArrayOutputStream data,
                                 int limit,String message) throws IOException {
        if(expected>limit) throw new Problem(message);
        byte[] buffer=new byte[16384];
        try(InputStream in=c.getInputStream()) {
            int n;
            while((n=in.read(buffer))>=0) {
                check();
                if(data.size()+n>limit) throw new Problem(message);
                data.write(buffer,0,n);
            }
        }
        if(expected>=0 && expected!=data.size()) throw partial();
    }

    private static String read(HttpURLConnection c,Charset fallback,long expected,boolean review) throws IOException {
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        readInto(c,expected,data,review?2*1024*1024:MAX_RESPONSE,review?"评论超过 2 MiB":"书源单页超过 8 MiB");
        byte[] bytes=data.toByteArray();
        String header=c.getContentType();
        Matcher charset=CHARSET.matcher(header==null?"":header);
        Charset actual=fallback;
        if(charset.find()) actual=encoding(charset.group(1));
        else if(header==null || header.toLowerCase(Locale.ROOT).contains("html")) {
            Matcher meta=CHARSET.matcher(new String(bytes,0,Math.min(2048,bytes.length),StandardCharsets.ISO_8859_1));
            if(meta.find()) actual=encoding(meta.group(1));
        }
        try {
            String result=actual.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return result.startsWith("\ufeff")?result.substring(1):result;
        } catch(CharacterCodingException bad) { throw new Problem("书源页面编码与实际内容不符"); }
    }
    private static void headers(Map<String,String> allowed,Object spec) throws Exception {
        if(spec==null || spec==JSONObject.NULL || spec.toString().trim().isEmpty()) return;
        JSONObject h=spec instanceof JSONObject?(JSONObject)spec:new JSONObject(spec.toString());
        for(Iterator<String> it=h.keys();it.hasNext();) {
            String name=it.next(), value=h.getString(name);
            if(!HEADERS.contains(name.toLowerCase(Locale.ROOT))) continue;
            if(value.length()>4096 || value.contains("\n") || value.contains("\r")
                    || value.contains("{{") || value.contains("@js:")) throw new Problem("书源请求头暂不支持");
            allowed.put(name,value);
        }
    }

    private static final class Link {
        final String address;
        final JSONObject options;
        Link(String link,boolean strict) throws JSONException {
            Matcher split=OPTIONS.matcher(link);
            if(!split.find()) {
                address=link;
                options=new JSONObject();
            } else {
                address=link.substring(0,split.start());
                JSONTokener reader=new JSONTokener(link.substring(split.end()));
                options=new JSONObject(reader);
                if(strict && reader.nextClean()!=0) throw new JSONException("options");
            }
        }
    }

    /** Resolve against the page which actually supplied the field. No DNS or network on the UI thread. */
    static String coverUrl(String base,String candidate) {
        if(candidate==null || candidate.length()>=4096) return "";
        String value=candidate.trim();
        if(value.isEmpty() || value.startsWith("#") || value.equalsIgnoreCase("null")) return "";
        try {
            String resolved=resolve(base,value);
            Link link=new Link(resolved,true);
            JSONObject opts=link.options;
            if(!"GET".equalsIgnoreCase(opts.optString("method","GET")) ||
                    !opts.optString("body","").trim().isEmpty() || opts.optBoolean("webView") ||
                    opts.has("js") || opts.has("webJs")) return "";
            URL u=new URL(link.address);
            if(u.toURI().getHost()==null || link.address.contains("@js:") ||
                    !("https".equals(u.getProtocol()) || "127.0.0.1".equals(u.getHost()) && u.getPort()>1024))
                return "";
            return resolved;
        } catch(Exception invalid) { return ""; }
    }

    static void downloadCover(Context c,JSONObject rule,String url,File output) throws IOException {
        check();
        String address=coverUrl("",url);
        if(address.isEmpty()) throw new Problem("封面链接无效或暂不支持");
        request(c,rule,null,address,"",1,output,null,null);
    }

    static String illustrationUrl(String page,String candidate) {
        if(candidate==null || candidate.length()>=4096 || OPTIONS.matcher(candidate).find()) return "";
        String url=coverUrl(page,candidate);
        int fragment=url.indexOf('#');
        if(fragment>=0) url=url.substring(0,fragment);
        try { return !url.isEmpty() && sameOrigin(page,url)?url:""; }
        catch(IOException invalid) { return ""; }
    }

    static void downloadIllustration(Context c,JSONObject rule,String page,String url,File output) throws IOException {
        if(url.isEmpty() || !url.equals(illustrationUrl(page,url))) throw new Problem("插图链接无效");
        request(c,rule,null,url,"",1,output,page,null);
    }

    private static void copyImage(HttpURLConnection conn,File output,int limit,long expected) throws IOException {
        if(expected>limit) throw limit==MAX_RESPONSE?new Problem("封面超过 8 MiB"):new OnlineArt.TooLarge();
        File temp=File.createTempFile("cover-download-",".tmp",output.getAbsoluteFile().getParentFile());
        try {
            int total=0;
            try(InputStream in=conn.getInputStream(); OutputStream out=new FileOutputStream(temp)) {
                byte[] buffer=new byte[16384];
                for(;;) {
                    check();
                    int n=in.read(buffer);
                    if(n<0) break;
                    if((total+=n)>limit) throw limit==MAX_RESPONSE?new Problem("封面超过 8 MiB"):new OnlineArt.TooLarge();
                    out.write(buffer,0,n);
                }
            }
            if(total==0 || expected>=0 && expected!=total) throw new Problem("图片未下载完整");
            check();
            Files.move(temp.toPath(),output.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { temp.delete(); }
    }

    static OnlineRequest get(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page)
            throws IOException {
        return request(c,rule,source,link,keyword,page,null,null,null);
    }

    // Rules have already been expanded by the parser. No source headers,
    // session, URL options, or further substitution of opaque identifiers.
    static OnlineRequest review(Context c,JSONObject plan) throws IOException,JSONException {
        return request(c,new JSONObject(),null,plan.getString("url"),"",1,null,null,plan);
    }

    private static OnlineRequest request(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page,
                                         File cover,String imagePage,JSONObject reviewPlan) throws IOException {
        return request(c,rule,source,link,keyword,page,cover,imagePage,reviewPlan,null);
    }

    static byte[] reviewIcon(Context c,String url) throws IOException {
        if(!ReviewEmoji.valid(url)) throw new Problem("无效的表情地址");
        ByteArrayOutputStream icon=new ByteArrayOutputStream();
        request(c,new JSONObject(),null,url,"",1,null,null,new JSONObject(),icon);
        return icon.toByteArray();
    }

    private static OnlineRequest request(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page,
                                         File cover,String imagePage,JSONObject reviewPlan,ByteArrayOutputStream icon) throws IOException {
        boolean review=reviewPlan!=null;
        check();
        try {
            if(review && OPTIONS.matcher(link).find()) throw new Problem("评论链接不能包含请求选项");
            Link spec=new Link(link,cover!=null);
            JSONObject options=spec.options;
            Transfer transfer=background.get();
            boolean preview=transfer!=null && transfer.linkPreview;
            if(preview && (options.has("body") || options.has("headers") ||
                    !"GET".equalsIgnoreCase(options.optString("method","GET"))))
                throw new Problem("分享链接不能包含自定义请求");
            link=spec.address;
            if(options.optBoolean("webView") || options.has("js") || options.has("webJs"))
                throw new Problem("这个书源需要网页脚本，暂不支持");
            Charset charset=review && reviewPlan.optBoolean("legacyHtml")?encoding("GB18030"):
                    cover!=null?UTF_8:encoding(options.optString("charset","UTF-8"));
            String method=options.optString("method","GET").toUpperCase(Locale.ROOT);
            if(!method.equals("GET") && (cover!=null || !method.equals("POST"))) throw new Problem("暂不支持该请求方式");
            URL url=target(source==null?"":source.item.url,review?link:expand(link,keyword,page,charset,false));
            Map<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            headers.put("User-Agent","Mozilla/5.0 (Linux; Android) LegadoPlus/1.0");
            // A page may link to an unrelated image host. Never forward any
            // source-specific header to it, even on the very first request.
            String origin=rule.optString("bookSourceUrl","");
            if(review && reviewPlan.has("referer")) {
                String ref=reviewPlan.getString("referer");
                if(!sameOrigin(url.toString(),ref)) throw new Problem("评论来源不匹配");
                headers.put("Referer",ref);
            }
            boolean allowHeaders=!review && cover==null && !preview;
            if(!allowHeaders && !origin.isEmpty()) {
                try { allowHeaders=sameOrigin(origin,url.toString()); }
                catch(IOException nonWebSourceId) { /* A logical source ID has no trusted origin. */ }
            }
            if(allowHeaders) {
                headers(headers,rule.opt("header"));
                headers(headers,options.opt("headers"));
            }
            if(cover!=null || !"GET".equals(method)) headers.remove("Range");
            String range=headers.get("Range");
            if(range!=null && (!REQUEST_RANGE.matcher(range).matches() || range.endsWith("=-")))
                throw new Problem("书源请求的字节范围无效");
            String raw=options.optString("body","").trim();
            boolean json=raw.startsWith("{") || raw.startsWith("[");
            byte[] payload=expand(raw,keyword,page,charset,json).getBytes(charset);
            if(payload.length>1024*1024) throw new Problem("书源请求内容过大");
            Backoff backoff=new Backoff(c);
            SourceRule eligible=preview || cover!=null?null:source;
            SourceSessions session=eligible==null?null:SourceSessions.forRequest(c,backoff.owner,eligible,url);
            for(int hop=0;hop<=5;hop++) {
                check();
                if(imagePage!=null && !sameOrigin(imagePage,url.toString()))
                    throw new Problem("已跳过跨站插图");
                backoff.target(url);
                backoff.admit(c,transfer);
                URL endpoint=Entry.sourceEndpoint(url);
                destination(c,endpoint);
                HttpURLConnection conn=(HttpURLConnection)endpoint.openConnection();
                conn.setConnectTimeout(imagePage==null && icon==null?9000:3000);
                conn.setReadTimeout(imagePage==null && icon==null?12000:4000);
                conn.setUseCaches(false);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod(method);
                if(transfer==null) foreground.incrementAndGet();
                try {
                    if(transfer!=null) transfer.begin(conn);
                    // DNS and background scheduling may have let another request receive a 429.
                    backoff.admit(c,transfer);
                    for(Map.Entry<String,String> h:headers.entrySet()) conn.setRequestProperty(h.getKey(),h.getValue());
                    if(session!=null) session.attach(conn);
                    if(imagePage!=null) {
                        conn.setRequestProperty("Referer",imagePage);
                        conn.setRequestProperty("Accept","image/*");
                    }
                    if(cover!=null || headers.containsKey("Range")) conn.setRequestProperty("Accept-Encoding","identity");
                    if(method.equals("POST")) {
                        if(!headers.containsKey("Content-Type"))
                            conn.setRequestProperty("Content-Type",json?"application/json":"application/x-www-form-urlencoded");
                        conn.setDoOutput(true);
                        conn.setFixedLengthStreamingMode(payload.length);
                        try(OutputStream out=conn.getOutputStream()) { out.write(payload); }
                    }
                    int code=conn.getResponseCode();
                    if(session!=null) session.receive(conn);
                    if(code==301 || code==302 || code==303 || code==307 || code==308) {
                        if(icon!=null || review && reviewPlan.has("referer")) throw new Problem("评论接口发生跳转");
                        String location=conn.getHeaderField("Location");
                        if(location==null) break;
                        URL next=target(url.toString(),location);
                        if(code==303 || code==301 || code==302) method="GET";
                        if(!sameOrigin(url.toString(),next.toString())) {
                            if(review) throw new Problem("已停止跨站评论跳转");
                            if(method.equals("POST")) throw new Problem("书源要求跨站提交，已停止访问");
                            headers.clear();
                            session=null;
                            eligible=null;
                        } else {
                            Problem login=SourceSessions.challenge(c,backoff.owner,eligible,url,next);
                            if(login!=null) {
                                if(transfer!=null) transfer.refusal=login;
                                throw login;
                            }
                        }
                        url=next;
                        continue;
                    }
                    if(code==429) throw backoff.received(conn,transfer);
                    if(code==401 || code==403) {
                        Problem refusal=code==401?SourceSessions.challenge(c,backoff.owner,eligible,url,null):null;
                        if(refusal==null) refusal=new Problem("书源要求登录或拒绝访问");
                        if(transfer!=null) transfer.refusal=refusal;
                        throw refusal;
                    }
                    if(code<200 || code>=300) {
                        if(transfer!=null && (code>=500 || code==408)) transfer.unavailable();
                        throw new Problem("书源请求失败（HTTP "+code+"）");
                    }
                    long expected=expectedBytes(conn,code,headers.get("Range"));
                    if(icon!=null) {
                        if(code!=200) throw partial();
                        readInto(conn,expected,icon,64*1024,"表情图片过大");
                        return null;
                    }
                    if(cover!=null) {
                        if(code!=200 && code!=206) throw new Problem("图片未下载完整");
                        copyImage(conn,cover,imagePage==null?MAX_RESPONSE:OnlineArt.IMAGE_BYTES,expected);
                        if(transfer!=null) transfer.outages=0;
                        return null;
                    }
                    OnlineRequest result=new OnlineRequest(url.toString(),read(conn,charset,expected,review));
                    if(transfer!=null) transfer.outages=0;
                    return result;
                } catch(Problem | OnlineArt.TooLarge expected) { throw expected; }
                catch(IOException network) {
                    if(transfer!=null) transfer.unavailable();
                    throw network;
                } finally {
                    if(transfer==null) foreground.decrementAndGet();
                    else transfer.connection=null;
                    conn.disconnect();
                }
            }
            throw new Problem("书源重定向次数过多");
        } catch(Problem | OnlineArt.TooLarge expected) { throw expected; }
        catch(SocketTimeoutException timeout) { throw new Problem("书源响应超时，请重试"); }
        catch(IOException io) { check(); throw new Problem("无法连接书源，请检查网络后重试"); }
        catch(Exception bad) { throw new Problem("书源请求格式暂不支持"); }
    }
}
