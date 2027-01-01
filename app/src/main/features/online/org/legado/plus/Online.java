// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.legado.plus.Books.Book;

/** Snapshot for one search. Network and parser work runs off the UI thread.
 * Check the live account and rule before using a result from an earlier screen. */
final class Online {
    static final String PREVIEW="本章网页仅提供试读，请在原站查看全文";
    static class Problem extends IOException {
        Problem(String description) { super(description); }
    }

    private final Context app;
    private final Sources snapshot;
    private final String account;
    Online(Context c) throws IOException {
        app=c.getApplicationContext();
        account=DavAccount.get(app).id;
        snapshot=Sources.load(app);
    }
    Map<String,Integer> reviewLabels() { return snapshot.reviews(app); }
    List<Sources.Item> enabled() {
        List<Sources.Item> choices=snapshot.items();
        choices.removeIf(item->!item.enabled);
        return choices;
    }
    // Compute on the search IO thread, using the same snapshot as the picker.
    // An explicit selection always takes its own binding, including aliases.
    List<Sources.Item> combinedSearch(List<Sources.Item> choices) {
        List<Sources.Item> combined=new ArrayList<>();
        Set<String> routes=new HashSet<>();
        for(Sources.Item item:choices) {
            if(item.web!=null) continue;
            if(item.publicReading) {
                try {
                    String raw=snapshot.rules.get(item.url).readingJson(app);
                    String route=new JSONObject(raw).getString("legadoPlusPublicRoute");
                    if(!route.isEmpty() && !routes.add(route)) continue;
                } catch(IOException | JSONException invalid) {
                    // Preserve the per-source error instead of hiding a malformed rule.
                }
            }
            combined.add(item);
        }
        return combined;
    }
    List<SourceRule> linkRules() {
        List<SourceRule> rules=new ArrayList<>();
        for(SourceRule rule:snapshot.rules.values()) if(rule.item.enabled && rule.item.web==null) rules.add(rule);
        return rules;
    }
    JSONObject linkInfo(SourceRule source,String url) throws IOException {
        try {
            JSONObject hit=new JSONObject().put("bookUrl",url);
            identify(hit,source);
            return info(hit);
        } catch(JSONException invalid) { throw new Problem("书籍链接无效"); }
    }
    private SourceRule rule(String url) throws IOException {
        if(!account.equals(DavAccount.get(app).id)) throw new Problem("账号已更改，请重新搜索");
        SourceRule current=Sources.load(app).rules.get(url), old=snapshot.rules.get(url);
        if(current==null) throw new Problem("缺少对应书源，请先导入或同步书源");
        if(current.item.web!=null) throw new Problem("请在网页书源中阅读");
        if(!current.item.enabled) throw new Problem("书源已停用，请在书源管理中启用");
        if(old==null || !current.version.equals(old.version) || !current.binding().equals(old.binding()))
            throw new Problem("书源已更新，请重新搜索");
        return current;
    }
    private SourceRule match(JSONObject object) throws IOException {
        SourceRule r=rule(object.optString("sourceUrl"));
        if(!r.binding().equals(object.optString("source")) ||
                !r.version.equals(object.optString("sourceVersion"))) throw new Problem("书源已更新，请重新搜索");
        return r;
    }
    private static String field(JSONObject obj,String key) {
        return obj.isNull(key)?"":obj.optString(key).trim();
    }
    private JSONObject parse(SourceRule r,String stage,String raw,OnlineRequest response) throws IOException {
        return parse(r,stage,raw,response,null);
    }
    private JSONObject parse(SourceRule r,String stage,String raw,OnlineRequest response,
                                    String context) throws IOException {
        OnlineRequest.check();
        try {
            if(r.publicReading) return OnlineParser.parse(app,stage,raw,response.url,response.body,context);
            return SourceScriptState.parse(app,account,r,stage,raw,response.url,response.body,context);
        } catch(Problem problem) { throw problem; }
        catch(OnlineParser.Problem invalid) {
            throw new Problem(invalid.getMessage());
        } catch(IOException error) {
            OnlineRequest.check();
            throw new Problem("书源规则无法解析当前页面，请检查规则或换源");
        }
    }
    private static String link(String base,String s) throws IOException {
        return s.isEmpty()?"":OnlineRequest.resolve(base,s);
    }
    private static void identify(JSONObject target,SourceRule r) throws JSONException {
        target.put("source",r.binding()).put("sourceName",r.item.name)
            .put("sourceUrl",r.item.url).put("sourceVersion",r.version).put("coverVersion",r.coverVersion());
    }
    boolean includes(String owner,Sources.Item item) {
        SourceRule selected=snapshot.rules.get(item.url);
        return account.equals(owner) && selected!=null && selected.item.enabled && item.version.equals(selected.version);
    }
    JSONObject search(String owner,Sources.Item item,String keyword,int page) throws IOException {
        if(!includes(owner,item))
            throw new Problem("书源或账号已变化，请重新选择书源");
        return search(item.url,keyword,page);
    }
    JSONObject search(String sourceUrl,String keyword,int page) throws IOException {
        SourceRule r=rule(sourceUrl);
        if(keyword.trim().isEmpty() || keyword.length()>256 || page<1) throw new Problem("请输入书名或作者");
        try {
            String raw=r.readingJson(app);
            JSONObject rule=new JSONObject(raw);
            String target=field(rule,"searchUrl");
            if(target.isEmpty()) target=field(rule,"ruleSearchUrl");
            if(target.isEmpty()) throw new Problem("书源未提供搜索地址");
            OnlineRequest pageData=OnlineRequest.get(app,rule,r,target,keyword.trim(),page);
            JSONObject result=parse(r,"search",raw,pageData);
            JSONArray items=result.getJSONArray("items"), rows=new JSONArray();
            Set<String> urls=new HashSet<>();
            for(int i=0;i<items.length();i++) {
                JSONObject hit=items.getJSONObject(i);
                String url=link(pageData.url,field(hit,"bookUrl"));
                if(url.isEmpty() || field(hit,"name").isEmpty() || !urls.add(url)) continue;
                hit.put("bookUrl",url).put("coverUrl",OnlineRequest.coverUrl(pageData.url,field(hit,"coverUrl")));
                identify(hit,r);
                rows.put(hit);
            }
            rule(sourceUrl);
            return new JSONObject().put("items",rows).put("hasMore",
                    rows.length()>0 && result.optBoolean("hasMore",true) && (r.publicReading || OnlineRequest.paged(target)));
        } catch(JSONException invalid) { throw new Problem("书源搜索结果格式不兼容"); }
    }

    // Keep selector bindings attached to this result only. Neither the source's
    // preferences nor the WebDAV binding should inherit a previous search hit.
    private static String selectedBook(JSONObject hit) throws JSONException {
        return new JSONObject().put("bookUrl",hit.getString("bookUrl"))
                .put("tocUrl",hit.optString("tocUrl"))
                .put("fields",hit.optJSONObject("__bookFields")).toString();
    }

    JSONObject info(JSONObject hit) throws IOException {
        return fetchDetail(hit,null,false).info();
    }

    private Detail fetchDetail(JSONObject hit,Book existing,boolean combine) throws IOException {
        SourceRule r=match(hit);
        try {
            String raw=r.readingJson(app), url=hit.getString("bookUrl");
            OnlineRequest response=OnlineRequest.get(app,new JSONObject(raw),r,url,"",1);
            JSONObject parsed=parse(r,"infoPage",raw,response,selectedBook(hit));
            JSONObject detail=new JSONObject().put("__bookFields",parsed.optJSONObject("__bookFields"));
            identify(detail,r);
            for(String key:new String[]{"name","author","intro","lastChapter","kind","wordCount","updateTime"}) {
                String value=field(parsed,key);
                detail.put(key,value.isEmpty()?field(hit,key):value);
            }
            String primary=OnlineRequest.coverUrl(response.url,field(parsed,"coverUrl"));
            String search=OnlineRequest.coverUrl(url,field(hit,"coverUrl"));
            String placeholder=OnlineRequest.coverUrl(response.url,field(parsed,"coverPlaceholder"));
            if(!placeholder.isEmpty()) {
                if(search.equals(placeholder)) search="";
                if(!primary.isEmpty()) detail.put("coverPlaceholder",placeholder);
            }
            detail.put("coverUrl",primary.isEmpty()?search:primary);
            if(!primary.isEmpty() && !search.isEmpty() && !primary.equals(search))
                detail.put("coverFallback",search);
            String toc=link(response.url,field(parsed,"tocUrl"));
            detail.put("bookUrl",url).put("tocUrl",toc.isEmpty()?url:toc);
            rule(r.item.url);
            // Public metadata and the full catalogue can share a page. Reuse only
            // this response, never a previous session or an ordinary scripted request.
            if(combine && r.publicReading && url.equals(response.url) && url.equals(detail.getString("tocUrl"))) {
                BitSet previews=new BitSet();
                return new Detail(detail,toc(detail,response,previews),existing,previews);
            }
            return new Detail(detail,null,existing);
        } catch(JSONException invalid) { throw new Problem("无法读取图书详情"); }
    }

    // Some sources return the full set of pages up front, others provide a
    // single continuation on each page. Respect the first page's order, never
    // follow each branch recursively, and keep the original per-request limits.
    private static final class Pages {
        final Deque<String> pending=new ArrayDeque<>();
        final Set<String> seen=new HashSet<>();
        final OnlineBook book;
        final int limit;
        int count;
        boolean listed;

        Pages(String first,OnlineBook book) {
            this.book=book;
            limit=book==null?128:64;
            pending.add(first);
        }

        String next() throws IOException {
            while(!pending.isEmpty()) {
                String target=pending.removeFirst();
                if(!seen.add(OnlineRequest.pageKey(target))) continue;
                if(++count>limit) throw excessive();
                return target;
            }
            return "";
        }

        Problem excessive() {
            return new Problem(book==null?"目录分页过多，请换源":"正文分页过多，请换源");
        }

        boolean accept(String requested,String landed) throws IOException {
            String key=OnlineRequest.pageKey(requested,landed);
            if(key.equals(OnlineRequest.pageKey(requested))) return true;
            if(count>1 && book!=null && (book.hasChapterPage(key) ||
                    book.hasChapterPage(OnlineRequest.pageKey(landed)))) return false;
            return seen.add(key);
        }

        void follow(String base,JSONObject parsed) throws IOException,JSONException {
            if(listed) return;
            JSONArray links=parsed.optJSONArray("nextUrls");
            int length=links==null?1:links.length();
            Set<String> fresh=new HashSet<>();
            for(int i=0;i<length;i++) {
                String value=links==null?field(parsed,"nextUrl"):links.getString(i).trim();
                if(value.isEmpty() || value.startsWith("#")) continue;
                String url=link(base,value);
                String key=OnlineRequest.pageKey(url);
                if(seen.contains(key)) {
                    if(length==1 && !OnlineRequest.hasFragment(url)) throw new Problem(book==null?
                        "目录分页链接重复，已保留原目录":"正文分页链接重复，未保存不完整的章节");
                    continue;
                }
                if(!fresh.add(key) || (book!=null && book.hasChapterPage(key))) continue;
                if(count+pending.size()>=limit) throw excessive();
                pending.addLast(url);
                if(count>1) break;
            }
            listed=pending.size()>1;
        }
    }

    JSONArray toc(JSONObject info) throws IOException {
        return toc(info,null,null);
    }

    private JSONArray toc(JSONObject info,OnlineRequest initial,BitSet previews) throws IOException {
        SourceRule r=match(info);
        String raw=r.readingJson(app);
        try {
            JSONObject spec=new JSONObject(raw);
            Set<String> seen=new HashSet<>();
            List<JSONObject> rows=new ArrayList<>();
            String selected=selectedBook(info);
            Pages pages=new Pages(info.getString("tocUrl"),null);
            boolean reverse=false;
            String volume="";
            for(String url;!(url=pages.next()).isEmpty();) {
                OnlineRequest response=initial!=null && pages.count==1 && r.publicReading && url.equals(initial.url)
                        ?initial:OnlineRequest.get(app,spec,r,url,"",pages.count);
                if(!pages.accept(url,response.url)) continue;
                JSONObject parsed=parse(r,"tocPage",raw,response,selected);
                JSONArray items=parsed.getJSONArray("items");
                if(items.length()==0) throw new Problem("目录分页为空，已保留原目录");
                if(pages.count==1) reverse=parsed.optBoolean("reverse");
                for(int i=0;i<items.length();i++) {
                    JSONObject row=items.getJSONObject(i);
                    // A volume label isn't a readable chapter, even if it has a placeholder URL.
                    if(row.optBoolean("isVolume")) { volume=field(row,"name"); continue; }
                    String address=link(response.url,field(row,"url"));
                    if(address.isEmpty() || !seen.add(address)) continue;
                    if(rows.size()>=TxtIndex.MAX_PARTS) throw new Problem("目录超过 16,384 章");
                    if(field(row,"name").isEmpty()) row.put("name","第 "+(rows.size()+1)+" 章");
                    if(!volume.isEmpty()) row.put("volume",volume);
                    rows.add(row.put("url",address));
                }
                pages.follow(response.url,parsed);
            }
            if(rows.isEmpty()) throw new Problem("未找到可读章节，请检查目录规则");
            if(reverse) Collections.reverse(rows);
            String previous="";
            for(int i=0;i<rows.size();i++) {
                JSONObject row=rows.get(i);
                // Keep transient web availability out of edition hashes and cloud metadata.
                if(Boolean.TRUE.equals(row.remove("webPreview")) && previews!=null) previews.set(i);
                String group=row.optString("volume");
                if(group.equals(previous)) row.remove("volume");
                previous=group;
            }
            rule(r.item.url);
            return new JSONArray(rows);
        } catch(JSONException invalid) { throw new Problem("书源目录格式不兼容"); }
    }

    void verify(JSONObject info) throws IOException { match(info); }
    String binding(String url) throws IOException { return rule(url).binding(); }
    static String id(JSONObject info) {
        return "cloud://"+Wire.bindingId(info.optString("source"),info.optString("bookUrl"));
    }
    // One lightweight index for a whole result list. The active edition and
    // the account's removal journal are projected exactly as on the shelf.
    static Set<String> shelfIds(Context app) {
        Set<String> ids=new HashSet<>();
        for(Book b:CloudShelf.visible(app,new Books(app).list()))
            if(b.id.startsWith("cloud://")) ids.add(b.id);
        return ids;
    }

    private Book shelfBook(JSONObject hit) throws IOException {
        match(hit);
        String id=id(hit);
        for(Book b:CloudShelf.visible(app,new Books(app).list())) {
            if(!id.equals(b.id)) continue;
            if(b.cloud) return b;
            OnlineBook local=b.online;
            if(local!=null && local.sourceUrl.equals(hit.optString("sourceUrl"))
                    && local.source.equals(hit.optString("source"))
                    && local.bookUrl.equals(hit.optString("bookUrl"))) return b;
            throw new Problem("书源关联已变化，请从书架查看");
        }
        return null;
    }

    private JSONObject cloudBinding(Book book,JSONObject hit) throws Problem {
        JSONObject binding=CloudShelf.savedBinding(app,account,book);
        if(binding!=null && (!binding.optString("source").equals(hit.optString("source")) ||
                !binding.optString("bookUrl").equals(hit.optString("bookUrl"))))
            throw new Problem("云端版本已变化，请重新同步书架");
        return binding;
    }

    record Detail(JSONObject info,JSONArray chapters,Book existing,BitSet previews) {
        Detail(JSONObject info,JSONArray chapters,Book existing) {
            this(info,chapters,existing,new BitSet());
        }
    }
    Detail searchDetail(JSONObject hit,JSONObject previous,boolean repair) throws IOException {
        Book book=shelfBook(hit);
        if(book==null) return previous==null?fetchDetail(hit,null,true):new Detail(previous,null,null);
        OnlineBook saved=book.online;
        try {
            if(book.cloud) {
                // A second device already supplied the catalogue address.
                // Only the catalogue itself needs to come from the site.
                JSONObject binding=cloudBinding(book,hit);
                if(binding==null) return previous==null?fetchDetail(hit,book,true):new Detail(previous,null,book);
                JSONObject detail=new JSONObject(hit.toString()).put("name",book.title)
                        .put("author",book.author).put("tocUrl",binding.getString("tocUrl"));
                return new Detail(detail,null,book);
            }
            JSONArray rows;
            try { rows=saved.catalogRows(); }
            catch(Problem damaged) {
                if(!repair) throw new Problem("本机目录已损坏，点重试可从书源恢复原目录");
                repairCatalog(saved);
                rows=saved.catalogRows();
            }
            JSONObject detail=new JSONObject(hit.toString()).put("name",book.title)
                    .put("author",book.author).put("tocUrl",saved.tocUrl);
            if(!book.intro.isEmpty()) detail.put("intro",book.intro);
            if(!saved.coverUrl.isEmpty()) detail.put("coverUrl",saved.coverUrl)
                    .put("coverFallback",saved.coverFallback).put("coverVersion",saved.coverVersion)
                    .put("coverPlaceholder",saved.coverPlaceholder);
            return new Detail(detail,rows,book);
        } catch(JSONException invalid) { throw new Problem("在线书籍记录不完整"); }
    }

    // Never treat a stale detail screen as permission to restore a removed
    // book, switch editions or overwrite a newer local table of contents.
    Book useDetail(JSONObject info,JSONArray rows,Book expected) throws IOException {
        Book current=shelfBook(info);
        if(current==null && expected==null) return add(info,rows);
        if(current==null || expected==null || current.cloud!=expected.cloud)
            throw new Problem("书架已变化，请返回搜索结果重新打开");
        if(current.cloud) {
            JSONObject binding=cloudBinding(current,info);
            if(binding!=null && !binding.optString("tocUrl").equals(info.optString("tocUrl")))
                throw new Problem("云端目录已更新，请返回搜索结果重新打开");
            Book local=new Books(app).addOnline(current.id,info,rows);
            local.cloudState=current.cloudState;
            return local;
        }
        if(!current.online.catalog.equals(expected.online.catalog))
            throw new Problem("目录已更新，请返回搜索结果重新打开");
        return current;
    }
    Book add(JSONObject info,JSONArray chapters) throws IOException {
        match(info);
        Book book=new Books(app).addOnline(id(info),info,chapters);
        registerAdded(book);
        afterAdd(book);
        return book;
    }
    void registerAdded(Book book) throws IOException {
        CloudShelf.membership(app,book,false);
        SourceSwitch.selectAdded(app,book);
    }
    void afterAdd(Book book) {
        OnlineCovers.prefetch(app,book);
        Sync.request(app);
    }

    // A synced entry isn't a local file. Match the shared rule binding before
    // opening the catalogue. Never use the DAV transport to fetch website data.
    JSONObject describe(Book placeholder,JSONObject binding) throws IOException {
        String source=binding.optString("source");
        SourceRule matched=null;
        for(SourceRule r:snapshot.rules.values()) if(r.binding().equals(source)) {
            matched=rule(r.item.url);
            break;
        }
        if(matched==null) throw new Problem("缺少这本书的书源，请先在 WebDAV 开启书源规则或导入原书源");
        try {
            JSONObject info=new JSONObject(binding.toString()).put("name",placeholder.title).put("author",placeholder.author);
            if(!id(info).equals(placeholder.id)) throw new Problem("书源与书籍不匹配");
            identify(info,matched);
            return info;
        } catch(JSONException invalid) { throw new Problem("在线书籍记录不完整"); }
    }

    Book materialize(Book placeholder,JSONObject binding) throws IOException {
        JSONObject info=describe(placeholder,binding);
        return new Books(app).addOnline(placeholder.id,info,toc(info));
    }

    void loadIntroduction(Book book) throws IOException {
        OnlineBook old=book.online;
        if(old==null) throw new Problem("只支持已加入本机的在线书");
        SourceRule r=rule(old.sourceUrl);
        if(!r.binding().equals(old.source)) throw new Problem("书源关联已变更，请重新搜索");
        try {
            // Only a name parsed from the new response can verify its identity.
            // Unlike search results, a saved title must never fill a missing hit.
            JSONObject hit=old.binding();
            identify(hit,r);
            JSONObject detail=info(hit);
            if(!id(detail).equals(book.id) || !book.title.equals(detail.optString("name")) ||
                    !book.author.isEmpty() && !book.author.equals(detail.optString("author")))
                throw new Problem("书源返回的书名或作者不一致");
            synchronized(app.getSharedPreferences("books-v1",0)) {
                match(detail);
                if(!account.isEmpty() && CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
                    throw new Problem("书籍已移出书架");
                new Books(app).saveIntroduction(book,detail);
            }
        } catch(JSONException invalid) { throw new Problem("在线书籍记录不完整"); }
    }

    Book refresh(Book book,String visible) throws IOException {
        OnlineBook old=book.online;
        if(old==null) throw new Problem("仅在线书籍可以刷新目录");
        SourceRule r=rule(old.sourceUrl);
        if(!r.binding().equals(old.source)) throw new Problem("书源关联已变更，请重新搜索");
        try {
            JSONObject detail=old.binding();
            identify(detail,r);
            JSONArray chapters=toc(detail);
            synchronized(app.getSharedPreferences("books-v1",0)) {
                rule(old.sourceUrl);
                if(!account.isEmpty() && CloudShelf.journal(app,account).getBoolean("hidden:"+CloudShelf.id(book.id),false))
                    throw new Problem("书籍已移出书架");
                return new Books(app).refreshOnline(book,chapters,visible);
            }
        } catch(JSONException invalid) { throw new Problem("在线书籍记录不完整"); }
    }

    // Repair only the exact snapshot on explicit retry. Never reassign an
    // existing index or reading offset to a different chapter.
    void repairCatalog(OnlineBook book) throws IOException {
        SourceRule r=rule(book.sourceUrl);
        if(!r.binding().equals(book.source)) throw new Problem("书源关联已变更，请重新搜索");
        try {
            JSONObject detail=new JSONObject().put("bookUrl",book.bookUrl).put("tocUrl",book.tocUrl);
            identify(detail,r);
            String raw=book.originalCatalog(toc(detail));
            synchronized(app.getSharedPreferences("books-v1",0)) {
                book.requireCurrent(app);
                rule(book.sourceUrl);
                book.install(raw);
            }
        } catch(JSONException invalid) { throw new Problem("无法恢复本机目录"); }
    }

    String reviewSpec(OnlineBook book) throws IOException {
        book.requireCurrent(app);
        SourceRule r=rule(book.sourceUrl);
        if(!r.binding().equals(book.source)) throw new Problem("书源关联已变更，请重新打开书籍");
        return r.reviewSpec(app,true);
    }

    JSONObject chapter(OnlineBook book,String address) throws IOException {
        SourceRule r=rule(book.sourceUrl);
        if(!r.binding().equals(book.source)) throw new Problem("书源关联已变更，请重新搜索");
        String raw=r.readingJson(app);
        try {
            JSONObject spec=new JSONObject(raw);
            Pages pages=new Pages(address,book);
            int index=book.index(address);
            // A continuation changes baseUrl only. Bind every part to the original catalogue entry.
            String context=new JSONObject().put("bookUrl",book.bookUrl).put("tocUrl",book.tocUrl)
                    .put("url",address).put("index",index).put("title",index<0?"":book.titles().get(index))
                    .put("next",index<0?"":book.link((index+1)%book.titles().size())).toString();
            StringBuilder text=new StringBuilder();
            int bytes=0;
            OnlineArt art=new OnlineArt();
            String webFont="";
            for(String next;!(next=pages.next()).isEmpty();) {
                OnlineRequest response=OnlineRequest.get(app,spec,r,next,"",pages.count);
                if(!pages.accept(next,response.url)) continue;
                JSONObject parsed=parse(r,"contentPage",raw,response,context);
                String found=parsed.optString("webFontHash","");
                if(!found.isEmpty()) {
                    if(!webFont.isEmpty() && !webFont.equals(found)) throw new Problem("本章节使用多种网页字体");
                    webFont=found;
                }
                String part=parsed.optString("text","");
                if(part.trim().isEmpty() || part.indexOf(0)>=0) throw new Problem("没有读到正文，请检查书源或登录要求");
                int length=part.getBytes(UTF_8).length;
                bytes+=length+(text.length()==0?0:1);
                if(bytes>OnlineBook.MAX_CHAPTER) throw new Problem("正文超过单章 2 MiB 上限");
                if(text.length()>0) text.append('\n');
                art.append(parsed,response.url,bytes-length,length);
                text.append(part);
                pages.follow(response.url,parsed);
            }
            rule(r.item.url);
            OnlineRequest.check();
            JSONObject document=art.document(text.toString(),account,r);
            OnlineFont.attach(app,spec,document,webFont);
            JSONObject meta=document.getJSONObject("meta");
            if(meta.has("webFontHash")) meta.put("accessChecked",true);
            return document;
        } catch(JSONException invalid) { throw new Problem("正文规则格式不兼容"); }
    }
}
