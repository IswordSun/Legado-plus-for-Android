// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One foreground device response. Never infer file identity or progress from a title. */
final class BoxShelf {
    enum Access {
        PHONE("手机可读"), DOWNLOAD("可下载"), CLOUD("仅云端"), REMOVED("已移出"), RECORD("仅记录");
        final String label;
        Access(String label) { this.label=label; }
    }

    private static final Pattern ORIGINAL=Pattern.compile("local://[0-9a-f]{64}");
    private static final Pattern SPACES=Pattern.compile("[\\s\\p{Z}]+");

    record Book(String id,String url,String name,String author,String chapter,String intro,
                String progress,boolean hasFile,boolean cloudOnly) {
        String detail() {
            return author+(author.isEmpty() || chapter.isEmpty()?"":"  ·  ")+chapter;
        }

        Access access(boolean hidden,boolean local) {
            if(ORIGINAL.matcher(url).matches()) {
                if(hidden) return Access.REMOVED;
                if(local) return Access.PHONE;
                if(!cloudOnly && hasFile && !id.isEmpty()) return Access.DOWNLOAD;
            }
            return cloudOnly?Access.CLOUD:Access.RECORD;
        }
    }

    record Row(Book book,Access access,String terms) {
        Row(Book book,Access access) {
            this(book,access,fold(book.name()+" "+book.author()+" "+book.chapter()));
        }
    }

    private static String fold(String value) {
        return SPACES.matcher(Normalizer.normalize(value,Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }

    static List<Row> filter(List<Row> rows,Access access,String query) {
        String match=fold(query);
        if(access==null && match.isEmpty()) return rows;
        String[] words=match.split(" ");
        List<Row> result=new ArrayList<>();
        next: for(Row row:rows) {
            if(access!=null && row.access()!=access) continue;
            for(String word:words) if(!row.terms().contains(word)) continue next;
            result.add(row);
        }
        return result;
    }

    static Access access(Books books,SharedPreferences journal,Book book) {
        String url=book.url();
        if(!ORIGINAL.matcher(url).matches()) return book.access(false,false);
        boolean hidden=journal.getBoolean("hidden:"+CloudShelf.id(url),false);
        Books.Book local=hidden?null:books.local(url);
        return book.access(hidden,local!=null && books.original(local)!=null);
    }

    private static String field(JSONObject item,String key) {
        return item.isNull(key)?"":item.optString(key).trim();
    }

    final String owner;
    final List<Row> rows;

    BoxShelf(Context host,Books books,JSONObject response) throws JSONException {
        owner=DavAccount.get(host).id;
        SharedPreferences journal=CloudShelf.journal(host,owner);
        JSONArray items=response.getJSONArray("items");
        rows=new ArrayList<>(items.length());
        for(int i=0;i<items.length();i++) {
            JSONObject item=items.getJSONObject(i);
            String title=ReaderNotes.label(field(item,"name"),"未命名书籍");
            String progress=item.optBoolean("finished")?"已读完":
                    Math.min(100,Math.max(0,item.optInt("progressPct")))+"%";
            Book b=new Book(field(item,"id"),field(item,"bookUrl"),title,
                    ReaderNotes.label(field(item,"author"),""),ReaderNotes.label(field(item,"chapterTitle"),""),
                    field(item,"intro"),progress,item.optBoolean("hasLocalFile"),item.optBoolean("cloudOnly"));
            rows.add(new Row(b,access(books,journal,b)));
        }
    }

    void update(String url,Access status) {
        for(int i=0;i<rows.size();i++) {
            Row row=rows.get(i);
            if(!row.book().url().equals(url)) continue;
            Access next=row.book().access(status==Access.REMOVED,status==Access.PHONE);
            if(next!=row.access()) rows.set(i,new Row(row.book(),next,row.terms()));
        }
    }
}
