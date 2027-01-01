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
    private final JSONObject metadata;
    private OnlineRequest(String url,String body) { this(url,body,null); }
    private OnlineRequest(String url,String body,JSONObject info) {
        this.url=url; this.body=body; metadata=info;
    }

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
        void end(HttpURLConnection conn) {
            if(connection==conn) connection=null;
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
    // Conscrypt wraps a socket closed during TLS negotiation in a
    // handshake error. Never retry a certificate error or a timeout.
    private static boolean earlyEof(IOException error) {
        Throwable failure=error;
        for(int i=0;failure!=null && i<6;i++,failure=failure.getCause()) {
            if(failure instanceof java.security.cert.CertificateException ||
                    failure instanceof javax.net.ssl.SSLPeerUnverifiedException ||
                    failure instanceof InterruptedIOException) return false;
            if(failure instanceof EOFException) return true;
            if(failure instanceof SocketException &&
                    ("Connection reset".equalsIgnoreCase(failure.getMessage()) ||
                     "Connection reset by peer".equalsIgnoreCase(failure.getMessage()))) return true;
        }
        return false;
    }
    private static void beforeRetry() throws InterruptedIOException {
        check();
        try { Thread.sleep(350); }
        catch(InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消");
        }
        check();
    }
    private static final Pattern CHOICES=Pattern.compile("<[^<>]*,[^<>]*>");
    private static final Pattern PAGE_NAME=Pattern.compile("\\b(?:page|searchPage)\\b");
    private static final Pattern PAGE_FIELD=Pattern.compile("\\{\\{\\s*(?:page|searchPage)\\s*\\}\\}");
    private static boolean scripted(String input) {
        // A literal simple URL can stay on the fast path. Send legacy
        // placeholders and structured POST templates through the shared lexer.
        if(input.contains("searchKey") || input.contains("searchPage") || input.contains("\"js\"")
                || input.contains("}}={{") || input.contains("{{") && OPTIONS.matcher(input).find()) return true;
        String simple=VARIABLE.matcher(input).replaceAll("");
        String value=simple.toLowerCase(Locale.ROOT);
        return value.contains("@js:") || value.contains("<js>") ||
                simple.contains("{{") || simple.contains("{page}") || simple.contains("{key}") ||
                CHOICES.matcher(simple).find();
    }
    static boolean paged(String value) {
        return PAGE_FIELD.matcher(value).find() || CHOICES.matcher(value).find()
                || scripted(value) && PAGE_NAME.matcher(value).find();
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
        // Check the template, not the user's expanded text. The latter
        // can legitimately contain a literal delimiter in a JSON value.
        String template=VARIABLE.matcher(raw).replaceAll("");
        if(template.contains("{{") || template.contains("<js>") || template.contains("@js:"))
            throw new Problem("书源链接含有未解析的脚本");
        return value;
    }
    static URL target(String base,String link) throws IOException {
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
    // Some source scripts encode a small JSON argument object in a data:
    // link. Only accept that shape. Never navigate to a data URI, run it,
    // or forward its options as headers or as the destination of a request.
    private static String dataArgument(String link) throws Problem {
        try {
            if(link.length()>=4096) throw new IllegalArgumentException();
            Link encoded=new Link(link,true);
            if(encoded.options.length()!=0 &&
                    (encoded.options.length()!=1 || !(encoded.options.opt("type") instanceof String type)
                     || !type.matches("[A-Za-z0-9_.-]{1,64}"))) throw new IllegalArgumentException();
            String address=encoded.address;
            int comma=address.indexOf(',');
            if(comma<1 || !address.substring(0,comma).matches("data:(?:application/json|[a-zA-Z][a-zA-Z0-9_.-]{0,63});base64"))
                throw new IllegalArgumentException();
            String base64=address.substring(comma+1);
            if(!base64.matches("[a-zA-Z0-9+/]+={0,2}")) throw new IllegalArgumentException();
            byte[] decoded=android.util.Base64.decode(base64,android.util.Base64.DEFAULT);
            JSONTokener reader=new JSONTokener(UTF_8.newDecoder().decode(ByteBuffer.wrap(decoded)).toString());
            if(!(reader.nextValue() instanceof JSONObject) || reader.nextClean()!=0) throw new IllegalArgumentException();
            return Wire.hex(decoded);
        } catch(Exception invalid) { throw new Problem("书源的内嵌链接无效"); }
    }
    static String resolve(String base,String link) throws IOException {
        if(link.startsWith("data:")) {dataArgument(link);return link;}
        Matcher m=OPTIONS.matcher(link);
        String value=m.find()?target(base,link.substring(0,m.start())).toString()+link.substring(m.start())
                :target(base,link).toString();
        if(value.getBytes(UTF_8).length>=4096) throw new Problem("书源链接过长");
        return value;
    }
    // Anchors share one HTTP response. POST options still distinguish two pages
    // on the same URL, including literal hashes in a JSON body.
    static String pageKey(String request) { return pageKey(request,null); }

    // A response URL never carries the rule's POST parameters. As on Kindle,
    // substitute only the address after a redirect, retaining the request options.
    static String pageKey(String request,String landed) {
        Matcher options=OPTIONS.matcher(request);
        boolean specified=options.find();
        String address=landed!=null?landed:(specified?request.substring(0,options.start()):request);
        int hash=address.indexOf('#');
        if(hash>=0) address=address.substring(0,hash);
        if(!specified) return address;
        String raw=request.substring(options.end()).trim();
        try { return address+","+Wire.canonical(new JSONObject(raw)); }
        catch(JSONException invalid) { return address+","+raw; }
    }

    static boolean hasFragment(String url) {
        int hash=url.indexOf('#');
        if(hash<0) return false;
        Matcher options=OPTIONS.matcher(url);
        return !options.find() || hash<options.start();
    }
    // Only validated, public book pages need the complete web layout. The
    // Android layout may advertise the full chapter count but omit the volumes.
    static String userAgent(String website,String address) {
        if(!website.isEmpty() && (address.startsWith(website+"/page/") ||
                address.startsWith(website+"/reader/"))) return "LegadoPlus/1.0";
        return "Mozilla/5.0 (Linux; Android) LegadoPlus/1.0";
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
    static final class Backoff {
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
    static Charset encoding(String name) throws IOException {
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

    private static String read(HttpURLConnection c,Charset fallback,long expected,boolean review,boolean script) throws IOException {
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        if(script) readInto(c,expected,data,4*1024*1024,"书源脚本单次响应超过 4 MiB");
        else readInto(c,expected,data,review?2*1024*1024:MAX_RESPONSE,review?"评论超过 2 MiB":"书源单页超过 8 MiB");
        return decode(data.toByteArray(),fallback,c.getContentType());
    }
    static String decode(byte[] bytes,Charset fallback,String header) throws IOException {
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

    static final class Link {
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

    static boolean readerPage(String address) {
        try {
            URL page=target("",address);
            return page.getPath().matches("/reader/[0-9]{1,32}");
        } catch(IOException invalid) { return false; }
    }

    // Never send inline script/options, credentials or request data to another app.
    static boolean publicPage(String address) {
        if(address==null || address.length()>4096 || OPTIONS.matcher(address).find()) return false;
        try {
            URL page=target("",address);
            return "https".equals(page.getProtocol()) && page.toURI().getHost()!=null
                    && page.getQuery()==null && page.getRef()==null && page.toString().equals(address);
        } catch(Exception invalid) { return false; }
    }

    static OnlineRequest publicCoverPage(Context c,String site,String book) throws IOException {
        if(!publicPage(book) || !sameOrigin(site,book)) throw new Problem("无法核对封面来源");
        return request(c,new JSONObject(),null,book,"",1,null,null,null,null,book);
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

    // The shared response object exposes only public metadata to JS.
    static JSONObject responseInfo(HttpURLConnection conn,int code) throws JSONException {
        JSONArray headers=new JSONArray();
        for(String key:new String[]{"content-type","content-language","date","last-modified","cache-control"}) {
            String value=conn.getHeaderField(key);
            if(value!=null && value.length()<=512) headers.put(new JSONArray().put(key).put(value));
        }
        String message=switch(code) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 204 -> "No Content";
            case 206 -> "Partial Content";
            case 404 -> "Not Found";
            case 410 -> "Gone";
            default -> "";
        };
        return new JSONObject().put("code",code).put("headers",headers).put("message",message)
                .put("ms",0).put("cookies",new JSONArray());
    }
    static OnlineRequest get(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page)
            throws IOException {
        if(source!=null && source.publicReading) {
            try {
                String data=rule.getJSONObject(SourceRule.PUBLIC).toString();
                String args=new JSONObject().put("key",keyword).put("page",page).toString();
                String address=OnlineParser.parse(c,"publicTarget",data,link,args).getString("link");
                // Drop the source reference deliberately. This read cannot
                // consult the login store, reuse headers or execute callbacks.
                return request(c,rule,null,address,"",1,null,null,null);
            } catch(OnlineParser.Problem error) { throw new Problem(error.getMessage()); }
            catch(JSONException error) { throw new Problem("公开阅读配置无效"); }
        }
        if(source!=null && !keyword.isEmpty() && link.contains("@js:") &&
                link.substring(link.indexOf("@js:")+4).trim().equals("fqBind(java,source);result=fqSearchApp(key,page)"))
            throw new Problem("该规则需要设备授权，请先导入公开阅读配置");
        if(source!=null && keyword.isEmpty() && link.startsWith("data:")) {
            Transfer transfer=background.get();
            if(transfer!=null && transfer.linkPreview) throw new Problem("分享链接不能使用内嵌请求");
            return new OnlineRequest(link,dataArgument(link));
        }
        return request(c,rule,source,link,keyword,page,null,null,null);
    }

    static JSONObject inlinePage(Context c,SourceRule source,JSONObject spec) throws IOException {
        Transfer transfer=background.get();
        if(transfer!=null && transfer.linkPreview) throw new Problem("分享链接不能使用内嵌请求");
        try {
            String base=SourceSessions.origin(c,source);
            Link link=new Link(spec.getString("url"),true);
            JSONObject opts=link.options;
            String verb=spec.getString("method");
            if(!verb.equals("connect")) {
                if(opts.length()>0 || !Arrays.asList("head","get","post").contains(verb))
                    throw new Problem("书源脚本请求格式无效");
                opts.put("method",verb);
                if(verb.equals("post")) opts.put("body",spec.getString("body"));
            }
            if(!spec.isNull("headers") && !spec.getString("headers").trim().isEmpty()) {
                JSONObject extra=new JSONObject(spec.getString("headers"));
                JSONObject h=opts.isNull("headers") ? new JSONObject() : new JSONObject(opts.getString("headers"));
                for(Iterator<String> it=extra.keys();it.hasNext();) {
                    String key=it.next();
                    h.put(key,extra.getString(key));
                }
                opts.put("headers",h);
            }
            String request=link.address+(opts.length()==0?"":","+opts);
            OnlineRequest reply=request(c,new JSONObject(source.json()),source,request,"",1,null,null,null,null,base);
            return reply.metadata.put("body",reply.body).put("url",reply.url);
        } catch(JSONException invalid) { throw new Problem("书源内嵌请求无效"); }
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

    static byte[] webFont(Context c,String raw) throws IOException {
        if(raw.length()>2048) throw new Problem("网页字体地址过长");
        URL url=target("",raw);
        URL endpoint=Entry.sourceEndpoint(url);
        destination(c,endpoint);
        if(url.getRef()!=null || (!c.getPackageName().equals("org.legado.plus.lab") &&
                url.getPort()!=-1 && url.getPort()!=443)) throw new Problem("网页字体地址无效");
        HttpURLConnection conn=(HttpURLConnection)endpoint.openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept-Encoding","identity");
            if(conn.getResponseCode()!=200) throw new Problem("无法获取网页字体");
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            readInto(conn,expectedBytes(conn,200,""),data,OnlineFont.LIMIT,"网页字体超过 2 MiB");
            return data.toByteArray();
        } finally { conn.disconnect(); }
    }

    static byte[] reviewIcon(Context c,String url) throws IOException {
        if(!ReviewEmoji.valid(url)) throw new Problem("无效的表情地址");
        ByteArrayOutputStream icon=new ByteArrayOutputStream();
        request(c,new JSONObject(),null,url,"",1,null,null,new JSONObject(),icon);
        return icon.toByteArray();
    }

    private static OnlineRequest request(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page,
                                         File cover,String imagePage,JSONObject reviewPlan,ByteArrayOutputStream icon) throws IOException {
        return request(c,rule,source,link,keyword,page,cover,imagePage,reviewPlan,icon,null);
    }

    private static OnlineRequest request(Context c,JSONObject rule,SourceRule source,String link,String keyword,int page,
                                         File cover,String imagePage,JSONObject reviewPlan,ByteArrayOutputStream icon,
                                         String inlineOrigin) throws IOException {
        boolean review=reviewPlan!=null;
        boolean reading=rule.has(SourceRule.PUBLIC) || (review && reviewPlan.optBoolean("publicReading"));
        check();
        try {
            if(review && OPTIONS.matcher(link).find()) throw new Problem("评论链接不能包含请求选项");
            Transfer transfer=background.get();
            boolean preview=transfer!=null && transfer.linkPreview;
            boolean interactive=source!=null && !preview && !review && cover==null;
            Backoff backoff=new Backoff(c);
            Object sourceHeaders=reading?null:rule.opt("header");
            boolean dynamicHeader=sourceHeaders instanceof String && (
                    sourceHeaders.toString().trim().startsWith("@js:") ||
                    sourceHeaders.toString().trim().startsWith("<js>"));
            // Only a keyword search can execute the authored searchUrl. Links
            // returned by a server or passed from a share intent stay data.
            boolean buildSearch=interactive && !keyword.isEmpty() && scripted(link);
            boolean buildDetail=interactive && inlineOrigin==null && keyword.isEmpty() && link.contains("@js:");
            if(interactive && (buildSearch || buildDetail || dynamicHeader)) {
                JSONObject args=new JSONObject().put("search",buildSearch).put("key",keyword).put("page",page);
                if(buildDetail) args.put("detail",link);
                JSONObject plan=SourceScriptState.parse(c,backoff.owner,source,"request",source.json(),
                        source.item.url,args.toString(),null);
                if(buildSearch || buildDetail) link=plan.getString("link");
                if(dynamicHeader) sourceHeaders=plan.getJSONObject("headers");
                check();
            } else if(dynamicHeader) sourceHeaders=null;
            Link spec=new Link(link,cover!=null || buildSearch || buildDetail || inlineOrigin!=null);
            JSONObject options=spec.options;
            if(preview && (options.has("body") || options.has("headers") ||
                    !"GET".equalsIgnoreCase(options.optString("method","GET"))))
                throw new Problem("分享链接不能包含自定义请求");
            link=spec.address;
            if(options.optBoolean("webView") || options.has("js") || options.has("webJs"))
                throw new Problem("这个书源需要网页脚本，暂不支持");
            Charset charset=review && reviewPlan.optBoolean("legacyHtml")?encoding("GB18030"):
                    cover!=null?UTF_8:encoding(options.optString("charset","UTF-8"));
            boolean publicQuery=review && reviewPlan.has("publicOrigin");
            boolean postQuery=publicQuery && reviewPlan.has("queryJson");
            String method=postQuery?"POST":options.optString("method","GET").toUpperCase(Locale.ROOT);
            if(!method.equals("GET") && !(inlineOrigin!=null && method.equals("HEAD")) && (cover!=null || !method.equals("POST"))) throw new Problem("暂不支持该请求方式");
            String base=inlineOrigin!=null?inlineOrigin:source==null?"":source.item.url;
            URL url=target(base,review || inlineOrigin!=null?link:expand(link,keyword,page,charset,false));
            if(inlineOrigin!=null && !sameOrigin(inlineOrigin,url.toString()))
                throw new Problem("书源的内嵌请求必须与原站同源");
            Map<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            JSONObject profile=reading && !review && cover==null?rule.optJSONObject(SourceRule.PUBLIC):null;
            headers.put("User-Agent",userAgent(profile==null?"":profile.optString("website",""),url.toString()));
            // A page may link to an unrelated image host. Never forward any
            // source-specific header to it, even on the very first request.
            String origin=rule.optString("bookSourceUrl","");
            if(interactive && source.formLogin()) origin=SourceSessions.origin(c,source);
            if(publicQuery && !sameOrigin(reviewPlan.getString("publicOrigin"),url.toString()))
                throw new Problem("评论请求必须与书源同站");
            if(review && reviewPlan.has("referer")) {
                String ref=reviewPlan.getString("referer");
                if(!sameOrigin(url.toString(),ref)) throw new Problem("评论来源不匹配");
                headers.put("Referer",ref);
            }
            boolean allowHeaders=!reading && !review && cover==null && !preview;
            if(!reading && !allowHeaders && !origin.isEmpty()) {
                try { allowHeaders=sameOrigin(origin,url.toString()); }
                catch(IOException nonWebSourceId) { /* A logical source ID has no trusted origin. */ }
            }
            if(allowHeaders) {
                if(!dynamicHeader || sameOrigin(origin,url.toString())) headers(headers,sourceHeaders);
                if(dynamicHeader && interactive && sourceHeaders instanceof JSONObject extra &&
                        sameOrigin(origin,url.toString())) {
                    if(extra.length()>32) throw new Problem("书源请求头过多");
                    for(Iterator<String> keys=extra.keys();keys.hasNext();) {
                        String name=keys.next();
                        if(!name.regionMatches(true,0,"X-",0,2)) continue;
                        String value=extra.getString(name);
                        FormSession.validate(name,value);
                        if(!value.isEmpty()) headers.put(name,value);
                    }
                }
                headers(headers,options.opt("headers"));
                if(inlineOrigin!=null && !options.isNull("headers")) {
                    JSONObject extra=new JSONObject(options.getString("headers"));
                    if(extra.length()>32) throw new Problem("书源请求头过多");
                    for(Iterator<String> it=extra.keys();it.hasNext();) {
                        String name=it.next();
                        if(!name.regionMatches(true,0,"X-",0,2)) continue;
                        String value=extra.getString(name);
                        FormSession.validate(name,value);
                        headers.put(name,value);
                    }
                }
            }
            if(cover!=null || !"GET".equals(method)) headers.remove("Range");
            String range=headers.get("Range");
            if(range!=null && (!REQUEST_RANGE.matcher(range).matches() || range.endsWith("=-")))
                throw new Problem("书源请求的字节范围无效");
            String raw=postQuery?reviewPlan.getString("queryJson"):options.optString("body","");
            if(inlineOrigin==null) raw=raw.trim();
            boolean json=raw.startsWith("{") || raw.startsWith("[");
            byte[] payload=(inlineOrigin==null && !postQuery?expand(raw,keyword,page,charset,json):raw).getBytes(charset);
            if(postQuery && (payload.length>32768 || !raw.startsWith("{"))) throw new Problem("评论查询无效");
            if(payload.length>1024*1024) throw new Problem("书源请求内容过大");
            SourceRule eligible=preview || cover!=null?null:source;
            SourceSessions session=eligible==null?null:SourceSessions.forRequest(c,backoff.owner,eligible,url);
            boolean recovered=false;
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
                    boolean renewable=hop==0 && session!=null && interactive && inlineOrigin==null
                            && imagePage==null && icon==null && range==null && method.equals("GET") && payload.length==0;
                    String sent=renewable?conn.getRequestProperty("Cookie"):null;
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
                    boolean safeRetry=hop==0 && (review || reading) && icon==null && source==null
                            && cover==null && session==null && method.equals("GET") && payload.length==0;
                    int code;
                    try {
                        code=conn.getResponseCode();
                    } catch(IOException noResponse) {
                        // The second attempt still checks cancellation, destination,
                        // TLS and backoff. Never retry a login, POST or body read.
                        check();
                        if(safeRetry && earlyEof(noResponse)) {
                            beforeRetry();
                            continue;
                        }
                        // A lookup may test reachability while building a search
                        // URL. Preserve code 0 only for a dropped read before
                        // the status line. Never mask TLS or body failures.
                        if(inlineOrigin==null || method.equals("POST") ||
                                noResponse instanceof javax.net.ssl.SSLException ||
                                noResponse instanceof InterruptedIOException ||
                                noResponse instanceof UnknownHostException) throw noResponse;
                        if(transfer!=null) transfer.unavailable();
                        JSONObject empty=new JSONObject().put("code",0).put("message","").put("ms",0)
                                .put("headers",new JSONArray()).put("cookies",new JSONArray());
                        return new OnlineRequest(url.toString(),"",empty);
                    }
                    if(safeRetry && (code==502 || code==504) && conn.getHeaderField("Retry-After")==null) {
                        beforeRetry();
                        continue;
                    }
                    if(session!=null) session.receive(conn);
                    if(code==301 || code==302 || code==303 || code==307 || code==308) {
                        if(inlineOrigin!=null && (code==307 || code==308) && method.equals("POST"))
                            throw new Problem("已停止重复提交书源请求");
                        if(reading) throw new Problem("公开阅读接口发生跳转，已停止访问");
                        if(icon!=null || publicQuery || review && reviewPlan.has("referer")) throw new Problem("评论接口发生跳转");
                        String location=conn.getHeaderField("Location");
                        if(location==null) break;
                        URL next=target(url.toString(),location);
                        if((code==303 || code==301 || code==302) && !method.equals("HEAD")) method="GET";
                        if(!sameOrigin(url.toString(),next.toString())) {
                            if(inlineOrigin!=null) throw new Problem("已停止书源内嵌请求跨站跳转");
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
                        if(reading) throw new Problem(review?"段评服务拒绝访问":"公开接口拒绝访问");
                        if(code==401 && renewable && session.recover(c,backoff.owner,eligible,url,sent,backoff,transfer)) {
                            recovered=true;
                            continue;
                        }
                        if(code==401 && recovered && hop==1) session.expire(c,backoff.owner,eligible);
                        Problem refusal=code==401?SourceSessions.challenge(c,backoff.owner,eligible,url,null):null;
                        if(refusal==null) refusal=new Problem("书源要求登录或拒绝访问");
                        if(transfer!=null) transfer.refusal=refusal;
                        throw refusal;
                    }
                    // A missing optional item in ajaxAll has a status but no
                    // page. It must not mask an authorization or server error.
                    if(inlineOrigin!=null && (code==404 || code==410))
                        return new OnlineRequest(url.toString(),"",responseInfo(conn,code));
                    if(code<200 || code>=300) {
                        if(transfer!=null && (code>=500 || code==408)) transfer.unavailable();
                        throw new Problem("书源请求失败（HTTP "+code+"）");
                    }
                    if(method.equals("HEAD")) return new OnlineRequest(url.toString(),"",responseInfo(conn,code));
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
                    String body=read(conn,charset,expected,review,inlineOrigin!=null);
                    // A few sites report a rejected login inside a successful
                    // HTTP reply. Use the same strict envelope as Kindle. Skip
                    // the extra parser process for ordinary pages and books.
                    boolean errorCandidate=code==200 && eligible!=null && eligible.item.loginHost!=null
                            && body.length()<=8192 && body.trim().startsWith("{")
                            && (body.contains("401") || body.contains("\\u"));
                    boolean hasCheck=!rule.isNull("loginCheckJs") && !rule.optString("loginCheckJs").trim().isEmpty();
                    if(eligible!=null && !review && (errorCandidate || hasCheck) && sameOrigin(origin,url.toString())) {
                        // A rule can ask the user to log in for many reasons. Only the
                        // strict response envelope permits an automatic retry.
                        boolean expired=errorCandidate &&
                                OnlineParser.parse(c,"loginError","","",body).optBoolean("required");
                        boolean required=expired;
                        if(!required && hasCheck) {
                            JSONObject checked=OnlineParser.parse(c,"checkedPage",eligible.json(),url.toString(),body,
                                    responseInfo(conn,code).put("device",SourceScriptState.device(c,backoff.owner,eligible)).toString(),
                                    null,ScriptHost.libraries(c,backoff.owner,eligible));
                            required=checked.optBoolean("required");
                            if(!required) body=checked.getString("body");
                        }
                        if(required) {
                            if(renewable && expired && session.recover(c,backoff.owner,eligible,url,sent,backoff,transfer)) {
                                recovered=true;
                                continue;
                            }
                            if(expired && recovered && hop==1) session.expire(c,backoff.owner,eligible);
                            Problem needed=SourceSessions.challenge(c,backoff.owner,eligible,url,null);
                            if(needed==null) needed=new Problem("书源要求登录，请在书源管理中检查登录方式");
                            if(transfer!=null) transfer.refusal=needed;
                            throw needed;
                        }
                    }
                    OnlineRequest result=new OnlineRequest(url.toString(),body,inlineOrigin==null?null:responseInfo(conn,code));
                    if(transfer!=null) transfer.outages=0;
                    return result;
                } catch(Problem | OnlineArt.TooLarge | OnlineParser.Problem expected) { throw expected; }
                catch(IOException network) {
                    if(transfer!=null) transfer.unavailable();
                    throw network;
                } finally {
                    if(transfer==null) foreground.decrementAndGet();
                    else transfer.end(conn);
                    conn.disconnect();
                }
            }
            throw new Problem("书源重定向次数过多");
        } catch(OnlineParser.Problem problem) { throw new Problem(problem.getMessage()); }
        catch(Problem | OnlineArt.TooLarge expected) { throw expected; }
        catch(SocketTimeoutException timeout) { throw new Problem("书源响应超时，请重试"); }
        catch(IOException io) { check(); throw new Problem("无法连接书源，请检查网络后重试"); }
        catch(Exception bad) { throw new Problem("书源请求格式暂不支持"); }
    }
}
