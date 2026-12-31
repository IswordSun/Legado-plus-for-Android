// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.json.JSONException;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Kindle annotations_v1. A revision is immutable, and a JSON null removes only that revision. */
final class Marks {
    private Marks() {}
    private static final int LIMIT=2048;
    static final int QUOTE_BYTES=2048;
    private static final String LOCAL="local://[0-9a-f]{64}";

    static final class Entry {
        final String revision,chapter,quote,note;
        final int index, start, end;
        private final JSONObject value;

        private Entry(String revision,JSONObject mark) throws JSONException {
            this.revision=revision;
            value=mark;
            chapter=mark.getString("chapter");
            int i;
            try { i=Integer.parseInt(chapter.substring(chapter.lastIndexOf('/')+1)); }
            catch(NumberFormatException invalid) { i=-1; }
            index=i;
            start=mark.getInt("start");
            end=mark.getInt("end");
            quote=mark.getString("quote");
            note=mark.getString("note");
        }

        boolean bookmark() { return start==end; }
        boolean matchesDocument(String document) { return document.equals(value.optString("document")); }

        // Match raw UTF-8 offsets first. After a text change require a unique
        // passage, preferring matching context on both sides, like Kindle.
        int locate(TxtPosition p) {
            if(!chapter.equals(p.chapter)) return -1;
            if(matchesDocument(p.document)) {
                int offset=p.offset(start);
                if(offset>=0 && (quote.isEmpty() ||
                        (p.bytes(offset)==start && p.body.startsWith(quote,offset)) ||
                        (start==0 && p.raw.startsWith(quote)))) return offset;
            }
            if(quote.isEmpty()) return -1;
            String before=value.optString("before"),after=value.optString("after");
            int at=before.isEmpty() && after.isEmpty() ? -1 : unique(p.raw,before+quote+after);
            if(at>=0) at+=before.length();
            else {
                int left=size(before)>=8?unique(p.raw,before+quote):-1;
                if(left>=0) left+=before.length();
                int right=size(after)>=8?unique(p.raw,quote+after):-1;
                if(left>=0 && right>=0 && left!=right) return -1;
                at=Math.max(left,right);
                if(at<0 && value.optBoolean("uniqueQuote",true)) at=unique(p.raw,quote);
            }
            return at<0 ? -1 : Math.max(0,at-(p.raw.length()-p.body.length()));
        }
    }

    private static int unique(String text,String quote) {
        int at=text.indexOf(quote);
        return at<0 || text.indexOf(quote,at+1)>=0 ? -1 : at;
    }

    static SharedPreferences store(Context c) {
        return c.getSharedPreferences("annotations-v1",Context.MODE_PRIVATE);
    }

    private static JSONObject read(Context c,String url) throws JSONException {
        String data=store(c).getString(url,null);
        return data==null ? new JSONObject().put("marks",new JSONObject()) : new JSONObject(data);
    }

    static int count(Context c,String url) {
        try { return read(c,url).getJSONObject("marks").length(); }
        catch(JSONException invalid) { return 0; }
    }

    static List<Entry> list(Context c,String url) throws JSONException {
        JSONObject live=read(c,url).getJSONObject("marks");
        List<Entry> entries=new ArrayList<>(live.length());
        for(Iterator<String> it=live.keys();it.hasNext();) {
            String id=it.next();
            entries.add(new Entry(id,live.getJSONObject(id)));
        }
        entries.sort(Comparator.comparingInt((Entry e)->e.index).thenComparingInt(e->e.start));
        return entries;
    }

    static String nearby(Context c,String url,JSONObject anchor,int fromByte,int toByte,ProgressPreview.Page page) {
        if(fromByte<0) return "";
        int at=anchor.optInt("offset"),best=3073;
        String quote="";
        try {
            for(Entry e:list(c,url)) {
                if(e.start<fromByte || e.end>toByte || e.bookmark() || e.quote.trim().isEmpty() || !e.chapter.equals(anchor.optString("chapter"))
                        || !e.value.optString("document").equals(anchor.optString("document"))) continue;
                int distance=Math.max(0,Math.max(e.start-at,at-e.end));
                if(distance<best && page.visible(e)) {
                    quote=e.quote;
                    best=distance;
                }
            }
        } catch(JSONException unavailable) { return ""; }
        return quote;
    }

    static synchronized void remove(Context c,String url,Entry entry) throws JSONException {
        JSONObject state=read(c,url);
        JSONObject live=state.getJSONObject("marks");
        requireCurrent(live,entry);
        live.remove(entry.revision);
        // Leave the observed revision in place until the server confirms its tombstone.
        store(c).edit().putString(url,state.toString()).apply();
    }

    private static JSONObject requireCurrent(JSONObject live,Entry entry) throws JSONException {
        JSONObject original=live.optJSONObject(entry.revision);
        if(original==null || !entry.revision.equals(revision(original)))
            throw new JSONException("批注已变更");
        return original;
    }

    static void verifySelection(Context c,String url,List<ReaderNotes.Item> rows) throws JSONException {
        JSONObject live=read(c,url).getJSONObject("marks");
        for(ReaderNotes.Item row:rows) requireCurrent(live,row.entry());
    }

    // Keep the anchor and any compatibility fields exactly as they were.
    // The next sync retires the observed revision and publishes the new one.
    static synchronized void edit(Context c,String url,Entry entry,String note) throws JSONException {
        check(!entry.bookmark());
        JSONObject state=read(c,url),live=state.getJSONObject("marks");
        JSONObject original=requireCurrent(live,entry);
        if(note.equals(entry.note)) return;
        replaceNote(url,live,entry.revision,original,note);
        store(c).edit().putString(url,state.toString()).apply();
    }

    private static void replaceNote(String url,JSONObject live,String key,JSONObject original,String note)
            throws JSONException {
        JSONObject replacement=new JSONObject(original.toString()).put("note",note)
                .put("syncNonce",UUID.randomUUID().toString().replace("-",""));
        validate(replacement,url.startsWith("cloud://")?null:url);
        live.remove(key);
        live.put(revision(replacement),replacement);
        checkSize(live);
    }

    // The chapter may have moved since the mark was made. Match the same
    // visible range as displayMarks, including its relocation checks.
    static Entry selection(List<Entry> entries,TxtPosition p,int from,int to) throws JSONException {
        Entry found=null;
        String quote=p.body.substring(from,to);
        for(Entry e:entries) {
            if(e.bookmark() || !e.quote.equals(quote) || e.locate(p)!=from) continue;
            if(found!=null) throw new JSONException("该选区有多条批注");
            found=e;
        }
        return found;
    }

    static boolean add(Context c,String url,TxtPosition p,int from,int to,String note) throws JSONException {
        return add(c,url,p,from,to,note,p.body.length());
    }

    static synchronized boolean add(Context c,String url,TxtPosition p,int from,int to,String note,int excerptEnd)
            throws JSONException {
        if(from<0 || to<from || to>excerptEnd || excerptEnd>p.body.length() || !url.equals(p.owner))
            throw new JSONException("无效位置");
        int start=p.bytes(from),end=p.bytes(to);
        if(start<0 || end<start) throw new JSONException("无效位置");
        String quote=from==to?p.bookmarkQuote(start):p.body.substring(from,to);
        if(from==to && quote.length()>excerptEnd-from) {
            int length=excerptEnd-from;
            while(length>0 && Character.isWhitespace(quote.charAt(length-1))) length--;
            quote=quote.substring(0,length);
        }
        String nonce=UUID.randomUUID().toString().replace("-","");
        JSONObject mark=new JSONObject().put("chapter",p.chapter).put("document",p.document)
                .put("start",start).put("end",end).put("quote",quote).put("note",note)
                .put("before",p.before(start)).put("after",p.after(start+size(quote)))
                .put("uniqueQuote",!quote.isEmpty() && unique(p.raw,quote)>=0).put("syncNonce",nonce);
        validate(mark,url.startsWith("cloud://")?null:url);
        JSONObject state=read(c,url),live=state.getJSONObject("marks");
        for(Iterator<String> it=live.keys();it.hasNext();) {
            String key=it.next();
            JSONObject other=live.getJSONObject(key);
            if(!p.chapter.equals(other.optString("chapter"))) continue;
            if(start==end) {
                if(p.document.equals(other.optString("document")) &&
                        other.optInt("start")==start && other.optInt("end")==end) return false;
            } else if(other.optInt("start")!=other.optInt("end") && quote.equals(other.optString("quote"))
                    && new Entry(key,other).locate(p)==from) {
                // Existing highlights are edited by revision. A sync may
                // have put one here while a new draft was open.
                if(note.isEmpty() || note.equals(other.optString("note"))) return false;
                throw new JSONException("批注已变更");
            }
        }
        check(live.length()<LIMIT);
        live.put(revision(mark),mark);
        checkSize(live);
        store(c).edit().putString(url,state.toString()).apply();
        return true;
    }

    private static int size(String s) { return s.getBytes(UTF_8).length; }

    private static void check(boolean valid) throws JSONException {
        if(!valid) throw new JSONException("批注格式或版本不匹配");
    }

    private static String field(JSONObject row,String key,int limit) throws JSONException {
        check(row.opt(key) instanceof String);
        String value=row.getString(key);
        check(value.indexOf(0)<0 && size(value)<=limit);
        return value;
    }

    private static int number(JSONObject row,String key) throws JSONException {
        Object n=row.opt(key);
        check(n instanceof Integer || n instanceof Long);
        long value=((Number)n).longValue();
        check(value>=0 && value<=2*1024*1024);
        return (int)value;
    }

    private static void validate(JSONObject mark,String local) throws JSONException {
        String chapter=field(mark,"chapter",4095);
        check(!chapter.isEmpty() && field(mark,"document",16).matches("[0-9a-f]{16}"));
        if(local!=null) check(chapter.startsWith(local+"/")
                && chapter.substring(local.length()+1).matches("[0-9]{1,10}"));
        int start=number(mark,"start"),end=number(mark,"end");
        String quote=field(mark,"quote",QUOTE_BYTES);
        check(end>=start && (start==end || size(quote)==end-start));
        field(mark,"note",256);
        for(String key:new String[]{"before","after"})
            if(mark.has(key) || mark.has("uniqueQuote")) field(mark,key,48);
        if(mark.has("uniqueQuote")) check(mark.get("uniqueQuote") instanceof Boolean);
        if(mark.has("syncNonce")) check(field(mark,"syncNonce",32).matches("[0-9a-f]{32}"));
        if(mark.has("androidKey")) {
            field(mark,"androidKey",23);
            field(mark,"androidNote",256);
        }
        for(Iterator<String> it=mark.keys();it.hasNext();) {
            Object v=mark.get(it.next());
            check(!(v instanceof JSONObject || v instanceof org.json.JSONArray));
        }
    }

    private static String revision(JSONObject mark) throws JSONException {
        return Wire.digest(Wire.canonical(mark));
    }

    private static void validateRevisions(JSONObject marks,String local,boolean cloud) throws JSONException {
        int live=0;
        for(Iterator<String> it=marks.keys();it.hasNext();) {
            String key=it.next();
            check(key.matches("[0-9a-f]{64}"));
            if(cloud && marks.isNull(key)) continue;
            JSONObject mark=marks.getJSONObject(key);
            validate(mark,local);
            check(revision(mark).equals(key) && ++live<=LIMIT);
        }
    }

    private static void validateDomain(JSONObject domain) throws JSONException {
        check(domain.length()==2 && number(domain,"version")==1);
        JSONObject books=domain.getJSONObject("books");
        for(Iterator<String> it=books.keys();it.hasNext();) {
            String id=it.next();
            JSONObject row=books.getJSONObject(id),binding=row.getJSONObject("binding");
            check(row.length()==2 && binding.length()==3);
            String source=field(binding,"source",255),url=field(binding,"bookUrl",4095),
                    toc=field(binding,"tocUrl",4095);
            check(!url.isEmpty() && !toc.isEmpty() && id.equals(Wire.bindingId(source,url)));
            boolean local="local-book".equals(source);
            if(local) check(url.matches(LOCAL) && toc.equals(url));
            else check(source.endsWith(".legado.json") && !source.contains("/") && !source.contains("\\"));
            validateRevisions(row.getJSONObject("marks"),local?url:null,true);
        }
    }

    private static void checkSize(JSONObject live) throws JSONException {
        check(live.length()<=LIMIT && size(live.toString())<=4*1024*1024);
    }

    // Stage all books before recording any observations. Retrying a 412 merges
    // the latest local edits again. No network calls are made while holding the lock.
    static boolean merge(Context c,String account,JSONObject remote) throws Exception {
        validateDomain(remote);
        List<Books.Book> books=new Books(c).list();
        // Cloud-only originals have a stable local:// hash before download.
        // Keep their marks available after a manual sync with auto-sync off.
        if(account.equals(DavAccount.get(c).id)) {
            for(Books.Book candidate:CloudShelf.available(c,new ArrayList<>(books),false))
                if(candidate.cloud && (candidate.id.startsWith("cloud://") || candidate.id.matches(LOCAL)))
                    books.add(candidate);
        }
        synchronized(Marks.class) {
            JSONObject cloud=remote.getJSONObject("books");
            SharedPreferences.Editor edits=store(c).edit();
            boolean changed=false,dirty=false;
            for(Books.Book b:books) {
                if(!b.cloud && !b.kindle) continue;
                String id=CloudShelf.id(b.id);
                if(b.cloud && !cloud.has(id)) continue;
                JSONObject state=read(c,b.id),live=state.getJSONObject("marks");
                if(live.length()==0 && !cloud.has(id) && !state.has("observed")) continue;
                validateRevisions(live,b.id.startsWith("local://")?b.id:null,false);
                JSONObject row=cloud.optJSONObject(id);
                if(row==null) row=new JSONObject().put("binding",b.binding()).put("marks",new JSONObject());
                else if(b.cloud && b.id.startsWith("cloud://")) {
                    // validateDomain already matched the source + URL to this ID.
                    check(!"local-book".equals(row.getJSONObject("binding").getString("source")));
                } else {
                    JSONObject identity=b.binding(), stored=row.getJSONObject("binding");
                    check(identity.getString("bookUrl").equals(stored.getString("bookUrl")) &&
                            identity.getString("source").equals(stored.getString("source")));
                }
                JSONObject target=row.getJSONObject("marks");
                String old=state.toString();
                if(reconcile(state,account,target)) {
                    cloud.put(id,row);
                    changed=true;
                }
                String next=state.toString();
                if(!old.equals(next)) {
                    edits.putString(b.id,next);
                    dirty=true;
                }
            }
            if(dirty && !edits.commit()) throw new java.io.IOException("无法保存批注");
            return changed;
        }
    }

    // Exact revision tombstones win. For identical content created on two devices
    // keep the lexicographically first revision, as Kindle's BTreeMap does.
    static boolean reconcile(JSONObject state,String account,JSONObject target) throws JSONException {
        JSONObject live=state.getJSONObject("marks"),merged=new JSONObject(),seen=new JSONObject();
        JSONObject observed=account.equals(state.optString("account"))?state.optJSONObject("observed"):null;
        boolean changed=false;
        if(observed!=null) for(Iterator<String> it=observed.keys();it.hasNext();) {
            String key=it.next();
            check(key.matches("[0-9a-f]{64}"));
            if(!live.has(key) && (!target.has(key) || !target.isNull(key))) {
                target.put(key,JSONObject.NULL);
                seen.put(key,true);
                changed=true;
            }
        }
        for(Iterator<String> it=live.keys();it.hasNext();) {
            String key=it.next();
            if(!target.has(key)) {
                target.put(key,live.getJSONObject(key));
                changed=true;
            }
        }
        Set<String> sorted=new TreeSet<>(),identical=new HashSet<>();
        for(Iterator<String> it=target.keys();it.hasNext();) sorted.add(it.next());
        for(String key:sorted) {
            if(target.isNull(key)) continue;
            JSONObject mark=target.getJSONObject(key);
            JSONObject content=new JSONObject();
            for(Iterator<String> it=mark.keys();it.hasNext();) {
                String name=it.next();
                if(!name.equals("syncNonce")) content.put(name,mark.get(name));
            }
            if(identical.add(revision(content))) merged.put(key,mark);
            else {
                target.put(key,JSONObject.NULL);
                changed=true;
            }
            seen.put(key,true);
        }
        checkSize(merged);
        state.put("marks",merged).put("account",account).put("observed",seen);
        return changed;
    }
}
