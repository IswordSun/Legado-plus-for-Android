// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Iterator;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Kindle reading_stats_v1. A ledger holds seconds, never rounded minutes. */
final class ReadingLedger {
    static final int LIMIT=16*1024*1024;
    private static final int DAYS=930, YEARS=5, BOOKS=16384;
    private static final Pattern ID=Pattern.compile("[0-9a-f]{32}");

    static JSONObject empty() throws JSONException {
        return new JSONObject().put("total",0).put("days",new JSONObject())
                .put("years",new JSONObject()).put("books",new JSONObject());
    }

    private static void check(boolean valid) throws JSONException {
        if(!valid) throw new JSONException("Invalid reading statistics");
    }

    // JSONObject accepts duplicate keys and coerces numbers. Check the wire format
    // before any conditional PUT, so a corrupt peer never gets silently rewritten.
    static JSONObject parse(String text,boolean devices) throws JSONException {
        try(JsonReader in=new JsonReader(new StringReader(text))) {
            JSONObject result=devices?map(in,true):ledger(in,false);
            check(in.peek()==JsonToken.END_DOCUMENT);
            return result;
        } catch(IOException|IllegalStateException|NumberFormatException|DateTimeException|ArithmeticException bad) {
            throw new JSONException("Invalid reading statistics");
        }
    }

    private static JSONObject map(JsonReader in,boolean devices) throws IOException, JSONException {
        JSONObject rows=new JSONObject();
        in.beginObject();
        while(in.hasNext()) {
            String key=in.nextName();
            check((devices || rows.length()<BOOKS) && ID.matcher(key).matches() && !rows.has(key));
            rows.put(key,ledger(in,!devices));
        }
        in.endObject();
        return rows;
    }

    private static long seconds(JsonReader in) throws IOException, JSONException {
        check(in.peek()==JsonToken.NUMBER);
        String raw=in.nextString();
        long number=Long.parseLong(raw);
        check(number>=0 && raw.equals(Long.toString(number)));
        return number;
    }

    static void validDate(int date) throws JSONException {
        int year=date/10000;
        check(year>0 && year<=9999);
        LocalDate.of(year,date/100%100,date%100);
    }

    private static JSONObject periods(JsonReader in,boolean annual) throws IOException, JSONException {
        JSONObject counts=new JSONObject();
        in.beginObject();
        while(in.hasNext()) {
            String key=in.nextName();
            int date=Integer.parseInt(key);
            check(counts.length()<(annual?YEARS:DAYS) && key.equals(Integer.toString(date)) && !counts.has(key));
            if(annual) check(date>=1 && date<=9999);
            else validDate(date);
            counts.put(key,seconds(in));
        }
        in.endObject();
        return counts;
    }

    private static long sum(JSONObject rows,boolean books) throws JSONException {
        long value=0;
        for(Iterator<String> it=rows.keys();it.hasNext();) {
            String key=it.next();
            value=Math.addExact(value,books?rows.getJSONObject(key).getLong("seconds"):rows.getLong(key));
        }
        return value;
    }

    private static JSONObject ledger(JsonReader in,boolean book) throws IOException, JSONException {
        JSONObject row=new JSONObject();
        in.beginObject();
        while(in.hasNext()) {
            String key=in.nextName();
            check(!row.has(key));
            if(key.equals("days")) row.put(key,periods(in,false));
            else if(key.equals(book?"seconds":"total")) row.put(key,seconds(in));
            else if(!book && key.equals("years")) row.put(key,periods(in,true));
            else if(!book && key.equals("books")) row.put(key,map(in,false));
            else if(book && key.equals("title")) {
                check(in.peek()==JsonToken.STRING);
                String title=in.nextString();
                check(title.indexOf(0)<0 && title.getBytes(UTF_8).length<=255 && UTF_8.newEncoder().canEncode(title));
                row.put(key,title);
            } else throw new JSONException("Unknown reading statistics field");
        }
        in.endObject();
        long total=row.getLong(book?"seconds":"total");
        check(sum(row.getJSONObject("days"),false)<=total);
        if(book) check(total>0 && row.has("title"));
        else check(sum(row.getJSONObject("years"),false)<=total && sum(row.getJSONObject("books"),true)<=total);
        return row;
    }

    private static int newest(JSONObject days) {
        int latest=0;
        for(Iterator<String> it=days.keys();it.hasNext();) latest=Math.max(latest,Integer.parseInt(it.next()));
        return latest;
    }

    private static void add(JSONObject counts,String key,long seconds) throws JSONException {
        counts.put(key,Math.addExact(counts.optLong(key),seconds));
    }

    private static void mergeCounts(JSONObject into,JSONObject from,int limit) throws JSONException {
        for(Iterator<String> it=from.keys();it.hasNext();) {
            String key=it.next();
            add(into,key,from.getLong(key));
        }
        if(into.length()<=limit) return;
        java.util.TreeSet<Integer> keys=new java.util.TreeSet<>();
        for(Iterator<String> it=into.keys();it.hasNext();) keys.add(Integer.valueOf(it.next()));
        while(into.length()>limit) into.remove(keys.pollFirst().toString());
    }

    // A restored backup can have the same device UUID as a newer cloud
    // snapshot. Reject divergent histories instead of overwriting either one.
    static boolean covers(JSONObject newer,JSONObject older) throws JSONException {
        if(newer.getLong("total")<older.getLong("total")) return false;
        for(String key:new String[]{"days","years"}) {
            JSONObject current=newer.getJSONObject(key), old=older.getJSONObject(key);
            int limit=key.equals("days")?DAYS:YEARS;
            int earliest=Integer.MAX_VALUE;
            if(current.length()==limit) {
                for(Iterator<String> it=current.keys();it.hasNext();)
                    earliest=Math.min(earliest,Integer.parseInt(it.next()));
            }
            for(Iterator<String> it=old.keys();it.hasNext();) {
                String date=it.next();
                if(current.length()==limit && Integer.parseInt(date)<earliest) continue;
                if(current.optLong(date)<old.getLong(date)) return false;
            }
        }
        JSONObject old=older.getJSONObject("books"), current=newer.getJSONObject("books");
        for(Iterator<String> it=old.keys();it.hasNext();) {
            String id=it.next();
            if(!current.has(id) || current.getJSONObject(id).getLong("seconds")<old.getJSONObject(id).getLong("seconds"))
                return false;
        }
        return true;
    }

    // When the local catalogue is full, keep recording global durations and
    // existing books. A new title must never jam all subsequent checkpoints.
    static void accumulate(JSONObject into,JSONObject source) throws JSONException {
        accumulate(into,source,false);
    }
    static void accumulate(JSONObject into,JSONObject source,boolean localCheckpoint) throws JSONException {
        add(into,"total",source.getLong("total"));
        mergeCounts(into.getJSONObject("days"),source.getJSONObject("days"),DAYS);
        mergeCounts(into.getJSONObject("years"),source.getJSONObject("years"),YEARS);
        JSONObject books=into.getJSONObject("books"), incoming=source.getJSONObject("books");
        for(Iterator<String> it=incoming.keys();it.hasNext();) {
            String id=it.next();
            JSONObject row=incoming.getJSONObject(id), old=books.optJSONObject(id);
            if(old==null) {
                if(localCheckpoint && books.length()>=BOOKS) continue;
                check(books.length()<BOOKS);
                // Later devices may share this book. Never alias a row (or its
                // days) from the wire document that will be conditionally PUT.
                JSONObject days=new JSONObject();
                mergeCounts(days,row.getJSONObject("days"),DAYS);
                books.put(id,new JSONObject().put("title",row.getString("title"))
                        .put("seconds",row.getLong("seconds")).put("days",days));
            } else {
                add(old,"seconds",row.getLong("seconds"));
                JSONObject days=old.getJSONObject("days"), other=row.getJSONObject("days");
                if(newest(other)>newest(days)) old.put("title",row.getString("title"));
                mergeCounts(days,other,DAYS);
            }
        }
    }

    static JSONObject interval(String id,String title,int day,long seconds) throws JSONException {
        validDate(day);
        check(seconds>0 && ID.matcher(id).matches());
        title=title.replace('\0',' ').trim();
        if(title.getBytes(UTF_8).length>255) {
            int end=0, bytes=0;
            while(end<title.length()) {
                int next=title.offsetByCodePoints(end,1);
                bytes+=title.substring(end,next).getBytes(UTF_8).length;
                if(bytes>255) break;
                end=next;
            }
            title=title.substring(0,end);
        }
        JSONObject result=empty().put("total",seconds);
        String date=String.valueOf(day);
        result.getJSONObject("years").put(String.valueOf(day/10000),seconds);
        result.getJSONObject("days").put(date,seconds);
        result.getJSONObject("books").put(id,new JSONObject().put("title",title).put("seconds",seconds)
                .put("days",new JSONObject().put(date,seconds)));
        return result;
    }
}
