// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import org.legado.plus.Books.Book;
import org.legado.plus.Online.Problem;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A link is only a suggestion. Keep the resolved edition and catalogue in
 * memory until the person who started this preview confirms it. */
final class BookLink {
    private static final String INVALID="请输入有效的书籍详情页链接";
    private static final String UNMATCHED="没有匹配的已启用书源，请先导入或启用对应书源";
    private static final String FAILED="无法获取书籍详情或目录，请检查链接或稍后重试";
    private final Context app;
    private final String account;
    private final Online online;
    private final SharedPreferences journal;
    private Preview current;
    private final Set<String> seen=new HashSet<>();

    record Preview(JSONObject info,JSONArray toc,boolean onShelf,long revision) {
        String name() { return info.optString("name"); }
        String author() { return info.optString("author"); }
        String intro() { return info.optString("intro"); }
        String sourceName() { return info.optString("sourceName"); }
        int chapters() { return toc.length(); }
    }
    private record Candidate(SourceRule rule,int score) {}
    private record Match(String url,List<Candidate> candidates) {}
    BookLink(Context context) throws IOException {
        app=context.getApplicationContext();
        account=DavAccount.get(app).id;
        journal=CloudShelf.journal(app,account);
        online=new Online(app);
    }
    private void check() throws IOException {
        OnlineRequest.check();
        if(!account.equals(DavAccount.get(app).id)) throw new Problem("账号已更改，请重新预览");
    }

    // Include unselected editions and cloud-only records, without opening a
    // chapter or changing the reader's choice of source.
    private Match match(String text) throws IOException,JSONException {
        List<SourceRule> rules=online.linkRules();
        JSONArray specs=new JSONArray();
        for(SourceRule rule:rules) specs.put(rule.linkSpec());
        JSONArray urls=new JSONArray();
        List<String> sources=new ArrayList<>();
        seen.clear();
        for(Book book:CloudShelf.available(app,new Books(app).list(),false)) {
            if(book.online!=null) {
                urls.put(book.online.bookUrl);
                sources.add(book.online.source);
            } else if(book.cloud && book.id.startsWith("cloud://")) {
                String raw=journal.getString("online:"+CloudShelf.id(book.id),null);
                if(raw==null) continue;
                JSONObject binding=new JSONObject(raw).getJSONObject("binding");
                urls.put(binding.getString("bookUrl"));
                sources.add(binding.getString("source"));
            } else continue;
            seen.add(book.id);
        }
        JSONObject match=OnlineParser.parse(app,"bookLink",specs.toString(),text,urls.toString());
        String url=match.optString("url");
        if(url.isEmpty()) throw new Problem(INVALID);
        if(url.startsWith("http://") && !app.getPackageName().equals("org.legado.plus.lab"))
            throw new Problem("请使用 HTTPS 书籍链接");
        Set<String> known=new HashSet<>();
        JSONArray hits=match.getJSONArray("existing"),scores=match.getJSONArray("scores");
        for(int i=0;i<hits.length();i++) known.add(sources.get(hits.getInt(i)));
        List<Candidate> ranked=new ArrayList<>();
        for(int i=0;i<rules.size();i++) {
            SourceRule rule=rules.get(i);
            // A saved edition takes precedence even when its site is down.
            // Falling through to another source could add a second copy.
            int score=known.isEmpty()?scores.getInt(i):known.contains(rule.binding())?6:0;
            if(score>0) ranked.add(new Candidate(rule,score));
        }
        ranked.sort(Comparator.comparingInt(Candidate::score).reversed()
                .thenComparing(c->c.rule.item.name).thenComparing(c->c.rule.binding()));
        if(ranked.isEmpty()) throw new Problem(UNMATCHED);
        return new Match(url,ranked);
    }

    Preview preview(String text) throws IOException {
        current=null;
        check();
        if(text==null || text.length()>=4096 || text.getBytes(UTF_8).length>=4096) throw new Problem(INVALID);
        long end=SystemClock.elapsedRealtime()+21000;
        Match match;
        try {
            match=match(text);
        } catch(JSONException invalid) { throw new Problem(FAILED); }
        for(Candidate candidate:match.candidates) {
            check();
            long remaining=end-SystemClock.elapsedRealtime();
            if(remaining<=0) break;
            Preview result=probe(candidate.rule,match.url,candidate.score==6,Math.min(8000,remaining));
            if(result!=null) {
                check();
                online.verify(result.info);
                current=result;
                return result;
            }
        }
        check();
        throw new Problem(FAILED);
    }

    private Preview probe(SourceRule rule,String url,boolean known,long timeout) throws IOException {
        OnlineRequest.Transfer transfer=new OnlineRequest.Transfer(()->{
            check();
            online.binding(rule.item.url);
        },true);
        FutureTask<Preview> task=new FutureTask<>(()->{
            OnlineRequest.background.set(transfer);
            try {
                JSONObject info=online.linkInfo(rule,url);
                if(info.optString("name").isEmpty() || !CloudShelf.text(info.optString("name"),256) ||
                   !CloudShelf.text(info.optString("author"),256) || !CloudShelf.text(info.optString("tocUrl"),4096))
                    return null;
                String key=CloudShelf.id(Online.id(info));
                long revision=journal.getLong("edit:"+key,0);
                JSONArray chapters=online.toc(info);
                return new Preview(info,chapters,known,revision);
            } finally { OnlineRequest.background.remove(); }
        });
        new Thread(task,"link-preview").start();
        try {
            return task.get(timeout,TimeUnit.MILLISECONDS);
        } catch(InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消");
        } catch(TimeoutException slow) {
            return null;
        } catch(ExecutionException failed) {
            if(failed.getCause() instanceof IOException) return null;
            throw new Problem(FAILED);
        } finally {
            if(!task.isDone()) { task.cancel(true); transfer.cancel(); }
        }
    }

    private boolean newEditions(Books books) {
        for(Book b:CloudShelf.available(app,books.list(),false))
            if(b.id.startsWith("cloud://") && !seen.contains(b.id)) return true;
        return false;
    }

    boolean add(Preview preview) throws IOException {
        check();
        if(preview==null || current!=preview) throw new Problem("请重新预览书籍");
        current=null;
        String id=Online.id(preview.info),key=CloudShelf.id(id);
        online.verify(preview.info);
        if(preview.onShelf) return false;
        Books books=new Books(app);
        if(!journal.getBoolean("hidden:"+key,false) &&
                (books.local(id)!=null || journal.contains("online:"+key))) return false;
        // Recheck normalized addresses outside the write locks only when
        // new books arrived. A different book must not cancel this preview.
        if(newEditions(books)) try {
            Match latest=match(preview.info.optString("bookUrl"));
            if(latest.candidates.get(0).score==6) throw new Problem("书架已更改，请重新预览");
        } catch(JSONException invalid) { throw new Problem(FAILED); }
        // Books holds the shelf lock and has already prepared the catalogue
        // and notified the offline queue. Never acquire that queue's lock
        // while holding the account lock.
        Book book=books.addOnline(id,preview.info,preview.toc,(added,change)->{
            synchronized(journal) {
                if(preview.revision!=journal.getLong("edit:"+key,0) || newEditions(books))
                    throw new Problem("书架已更改，请重新预览");
                synchronized(Sources.class) {
                    online.verify(preview.info);
                    synchronized(DavAccount.class) {
                        check();
                        Books.publishOnline(change);
                        online.registerAdded(added);
                    }
                }
            }
        });
        online.afterAdd(book);
        return true;
    }
}
