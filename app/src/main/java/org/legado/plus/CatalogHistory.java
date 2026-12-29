// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;

/** Local download receipts scoped to one site profile. Never persist the link or its title. */
final class CatalogHistory {
    private static final int LIMIT=1024;
    private final SharedPreferences prefs;
    private final String key,profile;
    private final LinkedHashMap<String,String> books=new LinkedHashMap<>();
    private final Map<String,Long> times=new HashMap<>();

    static String key(boolean comics,String owner) { return (comics?"kmoe.":"zlib.")+owner; }

    // Called off the UI thread. Newest receipts are at the end.
    CatalogHistory(SharedPreferences prefs,String key,String profile) {
        this.prefs=prefs;
        this.key=key;
        this.profile=profile;
        try {
            JSONArray rows=new JSONArray(prefs.getString(key+".imports","[]"));
            for(int i=Math.max(0,rows.length()-LIMIT);i<rows.length();i++) {
                JSONArray row=rows.getJSONArray(i);
                String hash=row.getString(0);
                books.put(hash,row.getString(1));
                times.put(hash,row.optLong(2,0));
            }
        } catch(JSONException invalid) { books.clear(); times.clear(); }
    }

    static String receipt(Map<String,String> books,String identity,URL request) {
        String id=books.get(Wire.digest(identity));
        if(id!=null) return id;
        // Older versions retained only the digest, so only an exact request can match them.
        String exact=CatalogLink.exact(request);
        return exact.equals(identity)?null:books.get(Wire.digest(exact));
    }

    record Match(String id,String title) {}

    record Entry(Books.Book book,boolean comics,long time) {}

    // Read the configured profiles only. Multiple links to one original share a row per site.
    static List<Entry> recent(Context context,SharedPreferences prefs,String owner) {
        Books library=new Books(context);
        ArrayList<Entry> rows=new ArrayList<>();
        for(boolean comics:new boolean[]{false,true}) {
            String key=key(comics,owner);
            String profile=prefs.getString(key+".profile",null);
            if(profile==null) continue;
            CatalogHistory history=new CatalogHistory(prefs,key,profile);
            LinkedHashMap<String,Long> ids=new LinkedHashMap<>();
            history.books.forEach((hash,id)->{
                ids.remove(id);
                ids.put(id,history.times.get(hash));
            });
            for(var entry:ids.entrySet()) {
                Books.Book book=available(context,library,owner,entry.getKey());
                if(book!=null) rows.add(new Entry(book,comics,entry.getValue()));
            }
        }
        // Legacy records have no timestamp. Keep their original newest-first order within a site.
        java.util.Collections.reverse(rows);
        rows.sort((a,b)->Long.compare(b.time,a.time));
        return rows;
    }

    Match match(Context context,Books library,String account,String link,URL request) {
        String id;
        synchronized(this) { id=receipt(books,link,request); }
        Books.Book book=available(context,library,account,id);
        return book==null?null:new Match(book.id,book.title);
    }

    static Books.Book available(Context context,Books library,String account,String id) {
        if(id==null || !id.startsWith("local://")) return null;
        Books.Book book=library.local(id);
        if(book==null || book.temporary || CloudShelf.journal(context,account).getBoolean("hidden:"+CloudShelf.id(id),false))
            return null;
        File file=library.original(book);
        return file!=null && file.length()>0 && file.canRead()?book:null;
    }

    synchronized void remember(String link,Books.Book book) {
        if(!book.kindle || book.temporary) return;
        // Generated files have no reusable link. Index their original without saving the Blob URL.
        String digest=Wire.digest(link==null?"generated:"+book.id:link);
        books.remove(digest);
        books.put(digest,book.id);
        times.put(digest,System.currentTimeMillis());
        if(books.size()>LIMIT) {
            String first=books.keySet().iterator().next();
            books.remove(first);
            times.remove(first);
        }
        JSONArray rows=new JSONArray();
        books.forEach((hash,id)->rows.put(new JSONArray().put(hash).put(id).put(times.get(hash))));
        synchronized(prefs) {
            if(profile.equals(prefs.getString(key+".profile",null)))
                prefs.edit().putString(key+".imports",rows.toString()).apply();
        }
    }
}
