// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONException;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A rule is inert data. Never evaluate a script or resolve a URL while importing or syncing.
 * JSON values stay in their original UTF-8 representation, including opaque vendor fields. */
final class SourceRule {
    private static final int MAX_RULES=16384;
    final Sources.Item item;
    static final String PUBLIC="legadoPlusPublicReading", ATTACH="legadoPlusAttach";
    final boolean webAuthorization,publicReading,companion;
    private volatile String readingView;
    final String key,version,file;
    final byte[] bytes;
    private final int start,end;
    private final Span header,linkPattern,search,review,login,library;
    private String coverHeader,coverVersion;
    // Resolved only by an explicit login or online request, never on import.
    volatile String scriptOrigin;

    private SourceRule(Sources.Item item,String file,byte[] bytes,int start,int end,Map<String,Span> fields) {
        this.item=item;
        this.key=Wire.digest(item.url);
        this.version=item.version;
        this.file=file;
        this.bytes=bytes;
        this.start=start;
        this.end=end;
        publicReading=item.publicReading;
        companion=fields.containsKey(ATTACH);
        header=fields.get("header");
        login=fields.get("loginUrl");
        Span auth=fields.get("loginWebAuth");
        webAuthorization=auth!=null && bytes[auth.start]!='n';
        review=fields.get("ruleReview");
        library=fields.get("jsLib");
        linkPattern=fields.getOrDefault("bookUrlPattern",fields.get("ruleBookUrlPattern"));
        search=fields.getOrDefault("searchUrl",fields.get("ruleSearchUrl"));
    }
    int size() { return end-start; }
    String json() { return new String(bytes,start,size(),UTF_8); }
    void write(OutputStream out) throws IOException { out.write(bytes,start,size()); }

    // Include the site for Kindle's built-in review providers, even without ruleReview.
    String reviewSpec(android.content.Context app,boolean reading) throws IOException {
        if(publicReading) {
            try {
                org.json.JSONObject review=new org.json.JSONObject(readingJson(app)).optJSONObject("ruleReview");
                return review==null?null:"["+Wire.quote(item.url)+","+review+"]";
            } catch(JSONException e) { throw new Online.Problem("公开段评配置无效"); }
        }
        if(review==null && !item.url.toLowerCase(Locale.ROOT).contains("jjwxc.net")) return null;
        String raw=review==null?"null":new String(bytes,review.start,review.size(),UTF_8);
        // The source picker only needs the flags. Include inline helpers
        // when parsing comments, never download a library in this path.
        if(reading && library!=null && library.size()<=262144 && bytes[library.start]=='"' &&
                (raw.contains("<js>") || raw.contains("@js:")))
            raw+=","+new String(bytes,library.start,library.size(),UTF_8);
        return "["+Wire.quote(item.url)+","+raw+"]";
    }

    // This projection is used only in the reader. Keep the imported JSON,
    // including its library, intact for editing, re-import and WebDAV.
    String readingJson(android.content.Context app) throws IOException {
        if(!publicReading) return json();
        String view=readingView;
        if(view==null) {
            try { readingView=view=OnlineParser.parse(app,"publicReading",json(),"","").toString(); }
            catch(OnlineParser.Problem error) { throw new Online.Problem(error.getMessage()); }
        }
        return view;
    }

    SourceRule attach(android.content.Context app,SourceRule patch,Set<String> services) throws Exception {
        org.json.JSONObject profile=OnlineParser.parse(app,"publicAttach",json(),"",patch.json()).getJSONObject("profile");
        for(String key:new String[]{"search","website","comments"}) {
            if(!profile.isNull(key)) services.add((key.equals("search")?"书名检索":key.equals("website")?"目录与正文":"只读段评")+
                    "  "+android.net.Uri.parse(profile.getString(key)).getHost());
        }
        if(!profile.isNull("font"))
            services.add("网页字体  "+android.net.Uri.parse(profile.getJSONObject("font").getString("url")).getHost());
        return replace(Collections.singletonMap(PUBLIC,profile.toString().getBytes(UTF_8)));
    }

    private static String loginHost(boolean form,String action) {
        if(form) return "";
        if(action.isEmpty()) return null;
        if(!action.startsWith("https://") && !action.startsWith("http://")) return "";
        android.net.Uri u=android.net.Uri.parse(action);
        String host=u.getHost();
        if(host==null || host.isEmpty() || u.getUserInfo()!=null) return null;
        return host.toLowerCase(Locale.ROOT)+(u.getPort()<0?"":":"+u.getPort());
    }

    // Link matching needs only two string fields, even for a large script-based rule.
    private String linkField(Span span) throws JSONException {
        if(span==null || bytes[span.start]=='n' || span.size()>4096*6+2) return "";
        String raw=new String(bytes,span.start,span.size(),UTF_8);
        return (String)new org.json.JSONTokener(raw).nextValue();
    }
    // Index only the login kind. A long script is never truncated into a URL.
    boolean formLogin() {
        if(item.loginHost==null || login==null || bytes[login.start]=='n') return false;
        String value=loginUrl();
        return value.isEmpty()?login.size()>4096:
                !(value.startsWith("https://") || value.startsWith("http://") ||
                        value.startsWith("/") && !value.startsWith("//") || value.startsWith("./"));
    }

    String loginUrl() {
        try { return linkField(login).trim(); }
        catch(JSONException ignored) { return ""; }
    }
    org.json.JSONObject linkSpec() throws JSONException {
        return new org.json.JSONObject().put("site",item.url).put("pattern",linkField(linkPattern))
                .put("search",linkField(search));
    }

    // A shelf URL already identifies its image. Only the request header can
    // change how it is fetched. Renaming or regrouping a rule must not break it.
    synchronized String coverVersion() {
        if(coverVersion!=null) return coverVersion;
        coverHeader="";
        if(!publicReading && header!=null && bytes[header.start]!='n') {
            if(header.size()>65536) return "";
            // The span was already validated as a string in read(). Android's
            // document reader rejects a single scalar outside its enclosing object.
            try {
                String raw=new String(bytes,header.start,header.size(),UTF_8);
                coverHeader=(String)new org.json.JSONTokener(raw).nextValue();
            } catch(JSONException invalid) { return ""; }
        }
        return coverVersion=Wire.digest(coverHeader);
    }

    synchronized org.json.JSONObject coverOptions() throws JSONException {
        if(coverVersion().isEmpty()) throw new JSONException("invalid image headers");
        return new org.json.JSONObject().put("bookSourceUrl",item.url).put("header",coverHeader);
    }

    String binding() {
        if(!file.isEmpty()) return file;
        return filename(item.name,item.url);
    }
    static String filename(String name,String url) {
        String safe=name.replaceAll("[^A-Za-z0-9_-]","_");
        int a=0,b=safe.length();
        while(a<b && safe.charAt(a)=='_') a++;
        while(b>a && safe.charAt(b-1)=='_') b--;
        return (a==b?"legado":safe.substring(a,Math.min(a+48,b)))+"-"+Wire.sourceSuffix(url);
    }

    static Dav.Body body(Map<String,SourceRule> entries) throws Dav.Problem {
        if(entries.size()>MAX_RULES) throw new Dav.Problem("书源数量超过上限");
        int length=2;
        for(SourceRule rule:entries.values()) {
            length+=Wire.quote(rule.item.url).getBytes(UTF_8).length+2+rule.size();
            if(length>ShelfDocument.LIMIT+1) throw new Dav.Problem("书源数据超过 16 MiB 上限，已保留原记录");
        }
        return new Dav.Body(entries.isEmpty()?2:length-1,out->{
            out.write('{');
            boolean first=true;
            for(SourceRule rule:entries.values()) {
                if(!first) out.write(',');
                first=false;
                out.write(Wire.quote(rule.item.url).getBytes(UTF_8));
                out.write(':');
                rule.write(out);
            }
            out.write('}');
        });
    }

    private static void check(boolean ok) throws JSONException {
        if(!ok) throw new JSONException("Invalid source rule");
    }
    private static final String PROFILES="legadoPlusPublicProfiles";
    // A separate document shape makes older readers reject this file instead
    // of treating the profiles as replacement sources with no selectors.
    private static boolean isProfileBundle(byte[] raw,int start,int end) throws IOException {
        try(JsonReader peek=reader(raw,start,end)) {
            if(peek.peek()!=JsonToken.BEGIN_OBJECT) return false;
            peek.beginObject();
            return peek.hasNext() && PROFILES.equals(peek.nextName());
        }
    }
    static Map<String,SourceRule> parse(byte[] raw,int start,int end,boolean cloud) throws Exception {
        check(end-start>0 && end-start<=ShelfDocument.LIMIT);
        Cursor cursor=new Cursor(raw,start,end);
        if(start+3<=end && raw[start]==(byte)0xef && raw[start+1]==(byte)0xbb && raw[start+2]==(byte)0xbf)
            cursor.p+=3;
        Map<String,SourceRule> rules=new LinkedHashMap<>();
        try(JsonReader in=reader(raw,start,end)) {
            boolean bundled=!cloud && isProfileBundle(raw,start,end);
            if(bundled) {
                in.beginObject();
                cursor.take('{');
                check(PROFILES.equals(in.nextName()));
                cursor.key();
                check(in.peek()==JsonToken.BEGIN_ARRAY);
            }
            boolean many=cloud || in.peek()==JsonToken.BEGIN_ARRAY;
            if(many) {
                if(cloud) in.beginObject(); else in.beginArray();
                cursor.take(cloud?'{':'[');
            }
            while(!many || in.hasNext()) {
                if(!rules.isEmpty()) cursor.take(',');
                String url=null;
                if(cloud) {
                    url=in.nextName();
                    cursor.key();
                }
                SourceRule rule=read(in,cursor,null);
                check(rule.companion==bundled && (!cloud || rule.item.url.equals(url)));
                if(bundled) check(rules.size()<64 && !rule.publicReading);
                if(rules.put(rule.item.url,rule)!=null) throw new Dav.Problem("同一批书源中有重复网址，请核对后再导入");
                check(rules.size()<=MAX_RULES);
                if(!many) break;
            }
            if(many) {
                if(cloud) in.endObject(); else in.endArray();
                cursor.take(cloud?'}':']');
            }
            if(bundled) {
                check(!rules.isEmpty() && !in.hasNext());
                in.endObject();
                cursor.take('}');
            }
            cursor.space();
            check(cursor.p==end && in.peek()==JsonToken.END_DOCUMENT);
        } catch(IllegalStateException | NumberFormatException | IOException bad) {
            if(bad instanceof Dav.Problem) throw bad;
            throw new JSONException("Invalid source JSON");
        }
        return rules;
    }
    private static JsonReader reader(byte[] bytes,int start,int end) {
        return new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes,start,end-start),UTF_8.newDecoder()));
    }
    private static SourceRule read(JsonReader in,Cursor cursor,Map<String,Span> copy) throws Exception {
        String name="",group="",url="",binding="",login="";
        boolean form=false;
        Boolean enabled=null,legacy=null;
        Map<String,Span> fields=copy==null?new TreeMap<>():copy;
        in.beginObject();
        cursor.take('{');
        int start=cursor.p-1;
        while(in.hasNext()) {
            String key=in.nextName();
            check(key.length()<=4096 && !fields.containsKey(key) && fields.size()<4096);
            if(!fields.isEmpty()) cursor.take(',');
            cursor.key();
            Span value=cursor.value();
            fields.put(key,value);
            JsonToken type=in.peek();
            if(type==JsonToken.NULL) {
                check(!key.equals(ATTACH) && !key.equals(PUBLIC));
                in.nextNull();
                continue;
            }
            switch(key) {
                case "bookSourceName": name=text(in,value,65536); break;
                case "bookSourceUrl": url=text(in,value,4096); break;
                case "bookSourceGroup": group=text(in,value,65536); break;
                case "kindleSourceFile": binding=text(in,value,4096); break;
                case "enabled": enabled=in.nextBoolean(); break;
                case "enable": legacy=in.nextBoolean(); break;
                case "enabledExplore": case "enabledCookieJar": case "loadWithBaseUrl": case "singleUrl":
                    check(type==JsonToken.BOOLEAN); in.skipValue(); break;
                case "bookSourceType":
                    if(type==JsonToken.STRING) { in.skipValue(); break; }
                    // fall through
                case "customOrder": case "weight": case "serialNumber":
                    check(type==JsonToken.NUMBER && value.size()<=12);
                    Integer.parseInt(in.nextString()); break;
                case "lastUpdateTime": case "respondTime":
                    check((type==JsonToken.STRING || type==JsonToken.NUMBER) && value.size()<=128);
                    String n=in.nextString().trim();
                    if(!n.isEmpty() && !"null".equalsIgnoreCase(n)) Long.parseLong(n);
                    break;
                case "ruleSearch": case "ruleExplore": case "ruleBookInfo":
                case "ruleToc": case "ruleContent": case "ruleReview":
                    ruleObject(in,key); break;
                case PUBLIC: case ATTACH:
                    check(type==JsonToken.BEGIN_OBJECT && value.size()<=16384);
                    in.skipValue(); break;
                case "jsLib":
                    check(type==JsonToken.STRING || type==JsonToken.BEGIN_OBJECT || type==JsonToken.BEGIN_ARRAY);
                    in.skipValue(); break;
                case "bookUrlPattern": case "concurrentRate": case "header":
                case "loginCheckJs": case "coverDecodeJs": case "exploreUrl": case "exploreScreen":
                case "searchUrl": case "bookSourceComment": case "variableComment":
                case "ruleBookUrlPattern": case "ruleFindUrl": case "ruleSearchUrl":
                case "ruleSearchList": case "ruleSearchName": case "ruleSearchAuthor":
                case "ruleSearchIntro": case "ruleSearchKind": case "ruleSearchLastChapter":
                case "ruleSearchUpdateTime": case "ruleSearchNoteUrl": case "ruleSearchBookUrl":
                case "ruleSearchCoverUrl": case "ruleSearchWordCount":
                case "ruleFindList": case "ruleFindName": case "ruleFindAuthor": case "ruleFindIntro":
                case "ruleFindKind": case "ruleFindLastChapter": case "ruleFindUpdateTime":
                case "ruleFindNoteUrl": case "ruleFindBookUrl": case "ruleFindCoverUrl": case "ruleFindWordCount":
                case "ruleBookInfoInit": case "ruleBookName": case "ruleBookAuthor": case "ruleIntroduce":
                case "ruleBookIntro": case "ruleBookKind": case "ruleBookLastChapter": case "ruleBookUpdateTime":
                case "ruleCoverUrl": case "ruleBookCoverUrl": case "ruleBookWordCount": case "ruleChapterUrl":
                case "ruleBookTocUrl": case "ruleChapterList": case "ruleChapterName": case "ruleContentUrl":
                case "ruleChapterUpdateTime": case "ruleChapterUrlNext": case "ruleTocUrlNext":
                case "ruleBookContent": case "ruleBookContentReplace": case "ruleContentUrlNext": case "ruleContentTitle":
                    check(type==JsonToken.STRING); in.skipValue(); break;
                case "loginUrl": check(type==JsonToken.STRING);login=in.nextString().trim();break;
                case "loginUi":
                    check(type==JsonToken.STRING || type==JsonToken.BEGIN_ARRAY || type==JsonToken.BEGIN_OBJECT);
                    if(type==JsonToken.STRING) {
                        String ui=in.nextString().trim();
                        form=!ui.isEmpty() && !"[]".equals(ui) && !"{}".equals(ui) && !"null".equals(ui);
                    }
                    else {
                        if(type==JsonToken.BEGIN_ARRAY) in.beginArray(); else in.beginObject();
                        form=in.hasNext();
                        while(in.hasNext()) { if(type==JsonToken.BEGIN_OBJECT) in.nextName(); in.skipValue(); }
                        if(type==JsonToken.BEGIN_ARRAY) in.endArray(); else in.endObject();
                    }
                    break;
                default: in.skipValue();
            }
        }
        in.endObject();
        cursor.take('}');
        check(!GroupData.trim(name).isEmpty() && !GroupData.trim(url).isEmpty());
        for(int i=0;i<url.length();i++) check(!Character.isISOControl(url.charAt(i)));
        if(!binding.matches("[A-Za-z0-9_-]{1,48}-[a-f0-9]{12}\\.legado\\.json") ||
                !binding.endsWith("-"+Wire.sourceSuffix(url))) binding="";
        if(copy!=null) return null; // Lengths only, for a targeted edit.
        // Only compare the rule fields, not a device-specific file name or an enable toggle.
        MessageDigest md=MessageDigest.getInstance("SHA-256");
        for(Map.Entry<String,Span> e:fields.entrySet()) {
            String k=e.getKey();
            if(k.equals("enabled") || k.equals("enable") || k.equals("kindleSourceFile")) continue;
            Span s=e.getValue();
            if(cursor.raw[s.start]=='n') continue; // Missing optional fields serialize as null on Kindle.
            md.update(Wire.quote(k).getBytes(UTF_8));
            if(cursor.raw[s.start]=='"') stringHash(md,cursor.raw,s);
            else if(cursor.raw[s.start]=='{' || cursor.raw[s.start]=='[') {
                // Order and pretty printing vary between writers. Compare a
                // structural representation, but do not rewrite the actual bytes.
                try(JsonReader value=reader(cursor.raw,s.start,s.end)) {
                    hashValue(md,value,k.startsWith("rule"),0);
                }
            } else md.update(cursor.raw,s.start,s.size());
            md.update((byte)0);
        }
        boolean active=enabled!=null?enabled:!Boolean.FALSE.equals(legacy);
        WebSource web=null;
        Span spec=fields.get("legadoPlusWeb");
        if(spec!=null && cursor.raw[spec.start]!='n') {
            Span search=fields.get("searchUrl");
            check(!form && spec.size()<=16384 && search!=null && search.size()<=16384);
            org.json.JSONObject options=new org.json.JSONObject(new String(cursor.raw,spec.start,spec.size(),UTF_8));
            String template=(String)new org.json.JSONTokener(new String(cursor.raw,search.start,search.size(),UTF_8)).nextValue();
            web=new WebSource(url,template,login,options.optString("libraryUrl"),
                    options.optString("shelfUrl"),options.optInt("desktopWidth",0));
        }
        Sources.Item item=new Sources.Item(url,name,group,active,loginHost(form,login),
                Wire.hex(md.digest()),web,fields.containsKey(PUBLIC));
        return new SourceRule(item,binding,cursor.raw,start,cursor.p,fields);
    }
    private static void hashValue(MessageDigest md,JsonReader in,boolean optional,int depth) throws Exception {
        check(depth<=96);
        switch(in.peek()) {
            case BEGIN_OBJECT:
                in.beginObject();
                Map<String,byte[]> entries=new TreeMap<>();
                while(in.hasNext()) {
                    String key=in.nextName();
                    if(optional && in.peek()==JsonToken.NULL) { in.nextNull(); continue; }
                    MessageDigest child=MessageDigest.getInstance("SHA-256");
                    hashValue(child,in,false,depth+1);
                    check(entries.size()<16384 && entries.put(key,child.digest())==null);
                }
                in.endObject();
                md.update((byte)'{');
                for(Map.Entry<String,byte[]> f:entries.entrySet()) {
                    md.update(Wire.quote(f.getKey()).getBytes(UTF_8));
                    md.update(f.getValue());
                }
                md.update((byte)'}');
                break;
            case BEGIN_ARRAY:
                in.beginArray();
                md.update((byte)'[');
                while(in.hasNext()) {
                    hashValue(md,in,false,depth+1);
                    md.update((byte)',');
                }
                in.endArray();
                md.update((byte)']');
                break;
            case STRING: md.update(Wire.quote(in.nextString()).getBytes(UTF_8)); break;
            case NUMBER: md.update(in.nextString().getBytes(UTF_8)); break;
            case BOOLEAN: md.update((byte)(in.nextBoolean()?'t':'f')); break;
            case NULL: in.nextNull(); md.update((byte)'n'); break;
            default: throw new JSONException("Invalid source value");
        }
    }

    // Decode escapes in place while hashing a multi-megabyte JS string.
    private static void stringHash(MessageDigest digest,byte[] raw,Span range) throws JSONException {
        Cursor cursor=new Cursor(raw,range.start+1,range.end-1);
        digest.update((byte)'"');
        int mark=cursor.p;
        while(cursor.p<cursor.end) {
            if(raw[cursor.p++]!='\\') continue;
            digest.update(raw,mark,cursor.p-1-mark);
            int code=cursor.escape();
            if(code<128) digest.update((byte)code);
            else digest.update(new String(Character.toChars(code)).getBytes(UTF_8));
            mark=cursor.p;
        }
        digest.update(raw,mark,cursor.end-mark);
        digest.update((byte)'"');
    }
    private static String text(JsonReader in,Span s,int max) throws Exception {
        check(in.peek()==JsonToken.STRING && s.size()<=max*6+2);
        String text=in.nextString();
        check(UTF_8.newEncoder().canEncode(text) && text.getBytes(UTF_8).length<=max);
        return text;
    }
    private static final String LIST=" checkKeyWord bookList name author intro kind lastChapter updateTime bookUrl coverUrl wordCount ";
    private static void ruleObject(JsonReader in,String key) throws Exception {
        if(in.peek()==JsonToken.STRING) {
            String json=in.nextString().trim();
            if(json.isEmpty() || "null".equalsIgnoreCase(json)) return;
            try(JsonReader nested=new JsonReader(new StringReader(json))) {
                check(nested.peek()==JsonToken.BEGIN_OBJECT);
                ruleObject(nested,key);
                check(nested.peek()==JsonToken.END_DOCUMENT);
            }
            return;
        }
        String known;
        switch(key) {
            case "ruleBookInfo": known=" init name author intro kind lastChapter updateTime coverUrl tocUrl wordCount canReName downloadUrls "; break;
            case "ruleToc": known=" preUpdateJs init chapterList chapterName chapterUrl formatJs isVolume isVip isPay updateTime nextTocUrl "; break;
            case "ruleContent": known=" content subContent title nextContentUrl webJs sourceRegex replaceRegex imageStyle imageDecode payAction callBackJs "; break;
            case "ruleReview": known=" reviewUrl avatarRule contentRule postTimeRule reviewQuoteUrl voteUpUrl voteDownUrl postReviewUrl postQuoteUrl deleteUrl "; break;
            default: known=LIST;
        }
        Set<String> keys=new HashSet<>();
        in.beginObject();
        while(in.hasNext()) {
            String name=in.nextName();
            check(keys.size()<4096 && keys.add(name));
            if(known.contains(" "+name+" ")) check(in.peek()==JsonToken.NULL || in.peek()==JsonToken.STRING);
            in.skipValue();
        }
        in.endObject();
    }

    // Match the Kindle field editor. Name and group already have their own form.
    enum Field {
        SEARCH("搜索地址","searchUrl","ruleSearchUrl"),
        LIST("搜索 · 列表","ruleSearch.bookList","ruleSearchList"),
        NAME("搜索 · 书名","ruleSearch.name","ruleSearchName"),
        DETAIL("搜索 · 详情地址","ruleSearch.bookUrl","ruleSearchNoteUrl","ruleSearchBookUrl"),
        CATALOG("详情 · 目录地址","ruleBookInfo.tocUrl","ruleChapterUrl","ruleBookTocUrl"),
        CHAPTERS("目录 · 章节列表","ruleToc.chapterList","ruleChapterList"),
        TITLE("目录 · 章节名","ruleToc.chapterName","ruleChapterName"),
        LINK("目录 · 正文地址","ruleToc.chapterUrl","ruleContentUrl"),
        BODY("正文 · 内容","ruleContent.content","ruleBookContent");

        final String title,path;
        final String[] aliases;
        Field(String title,String path,String... aliases) {
            this.title=title; this.path=path; this.aliases=aliases;
        }
    }

    // Keep the original JSON representation, including string-encoded sections
    // and legacy top-level rules. Only splice the selected string into its parent.
    final class Selector {
        String key,value;
        private String section,member;
        private boolean wrapped;
        private Span part;

        Selector(Field field) throws Exception {
            Map<String,Span> root=fields();
            int dot=field.path.indexOf('.');
            key=dot<0?field.path:field.path.substring(0,dot);
            Span parent=root.get(key);
            if(dot<0) value=scalar(parent);
            else {
                member=field.path.substring(dot+1);
                wrapped=parent!=null && bytes[parent.start]=='"';
                section=wrapped?scalar(parent):parent==null?"":new String(bytes,parent.start,parent.size(),UTF_8);
                section=section.trim();
                if(section.isEmpty() || "null".equalsIgnoreCase(section)) section="{}";
                byte[] raw=section.getBytes(UTF_8);
                Cursor cursor=new Cursor(raw,0,raw.length);
                cursor.take('{');
                try(JsonReader in=reader(raw,0,raw.length)) {
                    in.beginObject();
                    while(in.hasNext()) {
                        String name=in.nextName();
                        cursor.key();
                        Span span=cursor.value();
                        if(member.equals(name)) {
                            part=span;
                            if(in.peek()!=JsonToken.NULL) value=in.nextString();
                            break;
                        }
                        in.skipValue();
                        if(in.hasNext()) cursor.take(',');
                    }
                }
            }
            if(value==null) for(String alias:field.aliases) {
                value=scalar(root.get(alias));
                if(value!=null) { key=alias; section=null; break; }
            }
            if(value==null) value="";
        }
        private String scalar(Span s) throws JSONException {
            if(s==null || bytes[s.start]=='n') return null;
            return (String)new org.json.JSONTokener(new String(bytes,s.start,s.size(),UTF_8)).nextValue();
        }
        SourceRule update(String text) throws Exception {
            if(text.equals(value)) return SourceRule.this;
            if(!UTF_8.newEncoder().canEncode(text)) throw new Dav.Problem("规则包含无效字符");
            if(section==null) return change(key,text);
            byte[] raw=section.getBytes(UTF_8);
            String replacement=Wire.quote(text);
            if(part==null) {
                String prefix=section.substring(0,section.length()-1);
                replacement=prefix+(prefix.trim().equals("{")?"":",")+Wire.quote(member)+":"+replacement+"}";
            } else replacement=new String(raw,0,part.start,UTF_8)+replacement+
                    new String(raw,part.end,raw.length-part.end,UTF_8);
            if(wrapped) return change(key,replacement);
            return replace(Collections.singletonMap(key,replacement.getBytes(UTF_8)));
        }
    }

    private Map<String,Span> fields() throws Exception {
        // Retain the declared field order for older Kindles, whose baseline
        // included insertion order even on an enable-only change.
        Map<String,Span> fields=new LinkedHashMap<>();
        try(JsonReader in=reader(bytes,start,end)) { read(in,new Cursor(bytes,start,end),fields); }
        return fields;
    }

    // Targeted edits must not round unknown numbers or re-encode large JavaScript fields.
    SourceRule change(String... pairs) throws Exception {
        Map<String,byte[]> replacements=new LinkedHashMap<>();
        for(int i=0;i<pairs.length;i+=2) {
            String k=pairs[i],v=pairs[i+1];
            replacements.put(k,(k.equals("enabled")?v:Wire.quote(v)).getBytes(UTF_8));
        }
        return replace(replacements);
    }
    private SourceRule replace(Map<String,byte[]> replacements) throws Exception {
        Map<String,Span> fields=fields();
        for(String key:replacements.keySet()) fields.put(key,null);
        int length=1;
        for(Map.Entry<String,Span> f:fields.entrySet()) {
            length+=Wire.quote(f.getKey()).getBytes(UTF_8).length+2;
            length+=f.getValue()==null?replacements.get(f.getKey()).length:f.getValue().size();
        }
        if(length>ShelfDocument.LIMIT) throw new Dav.Problem("书源超过 16 MiB");
        byte[] revised=new byte[length];
        int p=0;
        for(Map.Entry<String,Span> f:fields.entrySet()) {
            revised[p]=(byte)(p==0?'{':','); p++;
            byte[] key=Wire.quote(f.getKey()).getBytes(UTF_8);
            System.arraycopy(key,0,revised,p,key.length); p+=key.length;
            revised[p++]=':';
            Span s=f.getValue();
            byte[] raw=s==null?replacements.get(f.getKey()):bytes;
            int n=s==null?raw.length:s.size();
            System.arraycopy(raw,s==null?0:s.start,revised,p,n); p+=n;
        }
        revised[p]='}';
        return parse(revised,0,revised.length,false).values().iterator().next();
    }

    // JsonReader validates structure and types. This cursor only tracks byte offsets in
    // the same input, so untouched values do not have to pass through a Java String.
    private static final class Span {
        final int start,end;
        Span(int start,int end) { this.start=start; this.end=end; }
        int size() { return end-start; }
    }
    private static final class Cursor {
        final byte[] raw;
        final int end;
        int p;
        Cursor(byte[] raw,int start,int end) { this.raw=raw; p=start; this.end=end; }
        void space() { while(p<end && raw[p]>=0 && raw[p]<=' ') p++; }
        void take(char c) throws JSONException { space(); check(p<end && raw[p]==c); p++; }
        void key() throws JSONException { take('"'); quoted(); take(':'); }
        void quoted() throws JSONException {
            while(p<end) {
                int ch=raw[p++]&255;
                if(ch=='"') return;
                if(ch=='\\') escape();
                else check(ch>=32);
            }
            throw new JSONException("Invalid source string");
        }
        int escape() throws JSONException {
            check(p<end);
            int c=raw[p++]&255;
            if(c=='u') {
                char unit=unit();
                check(!Character.isLowSurrogate(unit));
                if(!Character.isHighSurrogate(unit)) return unit;
                check(p+6<=end && raw[p++]=='\\' && raw[p++]=='u');
                char next=unit();
                check(Character.isLowSurrogate(next));
                return Character.toCodePoint(unit,next);
            }
            int index="\"\\/bfnrt".indexOf(c);
            check(index>=0);
            return "\"\\/\b\f\n\r\t".charAt(index);
        }
        char unit() throws JSONException {
            check(p+4<=end);
            int n=0;
            for(int i=0;i<4;i++) {
                int d=Character.digit(raw[p++]&255,16);
                check(d>=0);
                n=(n<<4)+d;
            }
            return (char)n;
        }
        Span value() throws JSONException {
            space(); int begin=p,depth=0;
            while(p<end) {
                byte c=raw[p];
                if(depth==0 && (c==',' || c=='}')) break;
                p++;
                if(c=='"') quoted();
                else if(c=='{' || c=='[') check(++depth<=96);
                else if(c=='}' || c==']') check(--depth>=0);
            }
            int limit=p;
            while(limit>begin && raw[limit-1]>=0 && raw[limit-1]<=' ') limit--;
            check(depth==0 && limit>begin);
            return new Span(begin,limit);
        }
    }
}
