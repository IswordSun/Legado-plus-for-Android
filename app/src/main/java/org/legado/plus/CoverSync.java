// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.legado.plus.Books.Book;
import org.legado.plus.GroupData.Change;

/** Kindle keeps immutable original previews separate from reversible, per-book edits. */
final class CoverSync {
    static final String EDITS="cover_edits_v1", ORIGINALS="shelf_covers_v1";
    private static final Pattern HASH=Pattern.compile("[a-f0-9]{64}");
    private static final int BATCH=16;
    private final Context c;
    private final Dav dav;
    private final String account;
    private final SharedPreferences prefs;
    private final Books store;
    private final Map<String,Book> books=new LinkedHashMap<>();
    private final Map<String,Change<String>> before=new HashMap<>();
    private final Set<String> published=new HashSet<>(), attempted=new HashSet<>();
    static final String RETRY="部分封面待重试";
    private boolean failed, changed, deferred;
    private String nextFetch;

    CoverSync(Context c,String account,Dav dav) {
        this.c=c;
        this.dav=dav;
        this.account=account;
        prefs=CloudCovers.index(c,account);
        store=new Books(c);
    }

    private void checkAccount() throws IOException {
        DavAccount current=DavAccount.get(c);
        if(!current.library || !account.equals(current.id)) throw new IOException("account changed");
    }

    private static String hash(Object raw) throws IOException {
        if(!(raw instanceof String) || !HASH.matcher((String)raw).matches()) throw new IOException("thumbnail id");
        return (String)raw;
    }

    private static String base(Book book) {
        if(book.id.startsWith("cloud://")) return Wire.digest("online-cover-v1:"+CloudShelf.id(book.id));
        return book.id.startsWith("local://")?book.id.substring(8):"";
    }

    private static Map<String,Change<String>> parse(JSONObject doc) throws IOException {
        Map<String,Change<String>> result=new HashMap<>();
        if(doc==null) return result;
        for(Iterator<String> it=doc.keys();it.hasNext();) {
            String key=it.next();
            JSONObject row=doc.optJSONObject(key);
            if(!GroupData.id(key) || row==null || row.length()!=2 || !row.has("value"))
                throw new IOException("cover edit");
            Object rev=row.opt("revision");
            if(!(rev instanceof Integer || rev instanceof Long) || row.optLong("revision")<=0 ||
                    row.optLong("revision")==Long.MAX_VALUE) throw new IOException("cover revision");
            String value=row.isNull("value")?null:hash(row.opt("value"));
            result.put(key,new Change<>(row.optLong("revision"),value));
        }
        return result;
    }

    private void publish(String digest,byte[] png) throws Exception {
        if(!published.contains(digest)) {
            checkAccount();
            dav.publishThumbnail(digest,png);
            published.add(digest);
        }
    }

    private Map<String,Change<String>> edits() throws Exception {
        Map<String,Change<String>> known=new LinkedHashMap<>();
        boolean pending=false;
        synchronized(CloudCovers.class) {
            for(String id:books.keySet()) {
                String value=prefs.getString("value:"+id,"");
                Change<String> entry=new Change<>(prefs.getLong("revision:"+id,0),value.isEmpty()?null:value);
                before.put(id,entry);
                if(entry.revision>0 && prefs.contains("value:"+id)) known.put(id,entry);
                pending|=prefs.getBoolean("pending:"+id,false);
            }
        }
        if(!pending) {
            // A restored server snapshot can lag behind a previously acknowledged choice.
            Map<String,Change<String>> seen=parse(dav.read(EDITS));
            if(known.entrySet().stream().noneMatch(e->e.getValue().wins(seen.get(e.getKey())))) return seen;
        }
        return parse(dav.sync(EDITS,"{}",doc->{
            checkAccount();
            Map<String,Change<String>> remote=parse(doc);
            boolean updated=false;
            for(Map.Entry<String,Change<String>> row:known.entrySet()) {
                String id=row.getKey();
                Change<String> edit=row.getValue();
                if(!edit.wins(remote.get(id))) continue;
                if(edit.value!=null && !published.contains(edit.value)) {
                    try { publish(edit.value,CloudCovers.read(c,account,edit.value)); }
                    catch(Exception error) { failed=true; continue; }
                }
                doc.put(id,new JSONObject().put("revision",edit.revision)
                        .put("value",edit.value==null?JSONObject.NULL:edit.value));
                updated=true;
            }
            return updated;
        }));
    }

    private static JSONObject validate(JSONObject doc) throws IOException {
        if(doc==null) return new JSONObject();
        for(Iterator<String> it=doc.keys();it.hasNext();) {
            String key=hash(it.next());
            hash(doc.opt(key));
        }
        return doc;
    }

    // Resume at the first deferred book, even if every previous transfer failed.
    private List<String> order(String key) {
        ArrayList<String> ids=new ArrayList<>(books.keySet());
        int start=ids.indexOf(prefs.getString(key,""));
        if(start>0) Collections.rotate(ids,-start);
        return ids;
    }

    private void resume(String key,String next) {
        if(next!=null) deferred=true;
        // A manual exchange can be followed immediately by process termination.
        // Flush the cursor on the cover worker before acknowledging this batch.
        if(!Objects.equals(next,prefs.getString(key,null)) && !prefs.edit().putString(key,next).commit())
            failed=true;
    }

    private JSONObject originals() throws Exception {
        JSONObject doc=validate(dav.read(ORIGINALS));
        Map<String,String> added=new LinkedHashMap<>();
        int count=0;
        String next=null;
        for(String id:order("nextPublish")) {
            Book b=books.get(id);
            String key=base(b);
            if(b.cloud || b.temporary || !HASH.matcher(key).matches()) continue;
            String existing=doc.optString(key,"");
            // Only a local copy of the identical book can replace a verified
            // legacy gray original. Never refetch the book or visit its source.
            if(!existing.isEmpty() && (b.online!=null || !b.rich ||
                    !existing.equals(prefs.getString("original:"+id,"")) ||
                    existing.equals(prefs.getString("colorChecked:"+key,"")))) continue;
            // Never contact a website or mark a pending download as missing during sync.
            File preview=null;
            if(b.online!=null) {
                preview=OnlineCovers.readyFile(c,account,b.online);
                if(preview==null) continue;
            } else if(!b.rich || "".equals(b.embeddedCover) || prefs.getBoolean("skip:"+key,false)) continue;
            if(++count>BATCH) { next=id; break; }
            checkAccount();
            try {
                if(!existing.isEmpty()) {
                    if(!CloudCovers.available(c,account,existing,true)) continue;
                    byte[] prior=CloudCovers.read(c,account,existing);
                    if(prior[25]!=0) {
                        prefs.edit().putString("colorChecked:"+key,existing).apply();
                        continue;
                    }
                }
                File embedded=preview!=null?preview:store.cover(b);
                if(embedded==null) {
                    if(b.embeddedCover==null) prefs.edit().putBoolean("skip:"+key,true).apply();
                    continue;
                }
                byte[] png=CoverImage.prepare(embedded);
                String digest=CloudCovers.digest(png);
                CloudCovers.store(c,account,digest,png,false);
                publish(digest,png);
                added.put(key,digest);
            } catch(CoverImage.Problem unsupported) {
                // The publication may have a cover Android cannot convert. Keep reading available.
            } catch(Exception failure) { failed=true; }
        }
        resume("nextPublish",next);
        if(added.isEmpty()) return doc;
        return dav.sync(ORIGINALS,"{}",latest->{
            checkAccount();
            validate(latest);
            boolean updated=false;
            for(Map.Entry<String,String> row:added.entrySet()) if(Objects.equals(
                    latest.opt(row.getKey()),doc.opt(row.getKey()))) {
                latest.put(row.getKey(),row.getValue());
                updated=true;
            }
            return updated;
        });
    }

    private boolean ensure(String id,String digest,boolean known) {
        if(digest.isEmpty() || CloudCovers.available(c,account,digest,known)) return true;
        if(attempted.contains(digest)) return false;
        if(attempted.size()>=BATCH) {
            if(nextFetch==null) nextFetch=id;
            return false;
        }
        attempted.add(digest);
        try {
            checkAccount();
            String encoded=dav.scalar("cover_thumbnail_"+digest);
            if(encoded==null || encoded.length()>((CloudCovers.MAX+2)/3)*4 || encoded.length()%4!=0)
                throw new IOException("thumbnail length");
            CloudCovers.store(c,account,digest,Base64.getDecoder().decode(encoded),false);
            changed=true;
            return true;
        } catch(Exception unavailable) { failed=true; return false; }
    }

    private void apply(String id,Book book,Change<String> remote,JSONObject originals) throws IOException {
        Change<String> local=before.get(id);
        boolean legacy=!prefs.contains("value:"+id);
        if(remote==null && local.revision>0) return;
        if(remote!=null && (remote.revision<local.revision || (!legacy && local.wins(remote)))) return;
        String old=prefs.getString(book.id,"");
        String previous=prefs.getString("original:"+id,"");
        String original=originals.optString(base(book),previous);
        long revision=remote==null?0:remote.revision;
        String value=remote==null || remote.value==null?"":remote.value;
        String display=value.isEmpty()?original:value;
        // Never replace a good thumbnail or acknowledge an edit before its bytes have been verified.
        if(!ensure(id,display,display.equals(old))) return;
        if(!value.isEmpty() && !ensure(id,original,original.equals(previous))) original=previous;
        synchronized(CloudCovers.class) {
            checkAccount();
            if(prefs.getLong("revision:"+id,0)!=local.revision) return; // edited during GET/PUT
            if(!prefs.getBoolean("pending:"+id,false) && revision==local.revision &&
                    (revision==0 || !legacy && value.equals(CloudCovers.custom(prefs,book))) &&
                    previous.equals(original) && display.equals(old)) return;
            prefs.edit().putString(book.id,display).putLong("revision:"+id,revision)
                    .putString("value:"+id,value).putString("original:"+id,original)
                    .remove("pending:"+id).apply();
            if(!display.equals(old)) CloudCovers.release(c,account,prefs,old);
            changed=true;
        }
    }

    String run() throws Exception {
        checkAccount();
        for(Book b:CloudShelf.visible(c,store.list())) {
            String id=CloudShelf.id(b.id);
            if((b.kindle || b.cloud) && GroupData.id(id)) books.put(id,b);
        }
        if(books.isEmpty()) return "";
        Map<String,Change<String>> remote=edits();
        JSONObject originals;
        try { originals=originals(); }
        catch(Exception unavailable) { originals=new JSONObject(); failed=true; }
        for(String id:order("nextFetch")) {
            checkAccount();
            apply(id,books.get(id),remote.get(id),originals);
        }
        resume("nextFetch",nextFetch);
        if(changed) CloudCovers.notifyShelf(c);
        return failed?RETRY:deferred?"剩余封面将在下次同步时继续处理":"";
    }
}
