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

        // Match raw UTF-8 offsets first. After a text change require a unique
        // passage, preferring matching context on both sides, like Kindle.
        int locate(TxtPosition p) {
            if(!chapter.equals(p.chapter)) return -1;
            if(p.document.equals(value.optString("document"))) {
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

    private static SharedPreferences store(Context c) {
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

    static synchronized void remove(Context c,String url,Entry entry) throws JSONException {
        JSONObject state=read(c,url);
        state.getJSONObject("marks").remove(entry.revision);
        // Leave the observed revision in place until the server confirms its tombstone.
        store(c).edit().putString(url,state.toString()).apply();
    }

    static synchronized boolean add(Context c,String url,TxtPosition p,int from,int to,String note)
            throws JSONException {
        if(from<0 || to<from || to>p.body.length() || !p.chapter.startsWith(url+"/"))
            throw new JSONException("无效位置");
        int start=p.bytes(from),end=p.bytes(to);
        if(start<0 || end<start) throw new JSONException("无效位置");
        String quote=from==to?p.bookmarkQuote(start):p.body.substring(from,to);
        String nonce=UUID.randomUUID().toString().replace("-","");
        JSONObject mark=new JSONObject().put("chapter",p.chapter).put("document",p.document)
                .put("start",start).put("end",end).put("quote",quote).put("note",note)
                .put("before",p.before(start)).put("after",p.after(start+size(quote)))
                .put("uniqueQuote",!quote.isEmpty() && unique(p.raw,quote)>=0).put("syncNonce",nonce);
        validate(mark,url);
        JSONObject state=read(c,url),live=state.getJSONObject("marks");
        for(Iterator<String> it=live.keys();it.hasNext();) {
            JSONObject other=live.getJSONObject(it.next());
            if(p.chapter.equals(other.optString("chapter")) && p.document.equals(other.optString("document"))
                    && other.optInt("start")==start && other.optInt("end")==end
                    && note.equals(other.optString("note"))) return false;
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
        String quote=field(mark,"quote",2048);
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
        synchronized(Marks.class) {
            JSONObject cloud=remote.getJSONObject("books");
            SharedPreferences.Editor edits=store(c).edit();
            boolean changed=false,dirty=false;
            for(Books.Book b:books) {
                if(b.cloud || !b.kindle || !b.id.matches(LOCAL)) continue;
                String id=Wire.bindingId(b.id);
                JSONObject state=read(c,b.id),live=state.getJSONObject("marks");
                if(live.length()==0 && !cloud.has(id) && !state.has("observed")) continue;
                validateRevisions(live,b.id,false);
                JSONObject row=cloud.optJSONObject(id);
                if(row==null) row=new JSONObject().put("binding",Wire.binding(b.id)).put("marks",new JSONObject());
                else check(b.id.equals(row.getJSONObject("binding").getString("bookUrl")));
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
