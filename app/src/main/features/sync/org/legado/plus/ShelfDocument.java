// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.util.JsonReader;
import android.util.JsonToken;
import java.io.*;
import java.util.*;
import org.json.JSONException;
import org.json.JSONObject;
import org.legado.plus.GroupData.Change;
import static java.nio.charset.StandardCharsets.UTF_8;

/** shelf_data_v1 contains both organization and a potentially large map of source rules.
 * Keep the latter byte-for-byte, including numeric literals, JS text and unknown rule fields. */
final class ShelfDocument {
    static final String DOMAIN="shelf_data_v1";
    static final int LIMIT=16*1024*1024, LOCAL_LIMIT=4*1024*1024;
    static final String EMPTY="{\"organization\":{\"groups\":{},\"members\":{},\"pins\":{}},\"sources\":{}}";
    final GroupData data=new GroupData();
    private byte[] original;
    private int sourceStart,sourceEnd;

    // Keep one bounded UTF-8 response. With Content-Length the backing array is
    // allocated once. Chunked responses grow on demand, without toByteArray().
    private static final class Buffer extends ByteArrayOutputStream {
        Buffer(int capacity) { super(capacity); }
        ShelfDocument rules() throws IOException,JSONException {
            try(JsonReader in=new JsonReader(new InputStreamReader(
                    new ByteArrayInputStream(buf,0,count),UTF_8.newDecoder()))) {
                validateSources(in);
                check(in.peek()==JsonToken.END_DOCUMENT);
                ShelfDocument doc=new ShelfDocument();
                doc.original=buf;
                doc.sourceEnd=count;
                return doc;
            }
        }
        ShelfDocument parse() throws JSONException {
            Reader reader=new InputStreamReader(new ByteArrayInputStream(buf,0,count),UTF_8.newDecoder());
            return ShelfDocument.parse(reader,buf,count);
        }
    }
    static ShelfDocument read(InputStream in,long length,boolean rulesOnly) throws IOException,JSONException {
        if(length>LIMIT) throw new Dav.Problem("同步文件超出 Kindle 兼容上限");
        Buffer bytes=new Buffer(length>0?(int)length:8192);
        byte[] chunk=new byte[8192];
        for(int n;(n=in.read(chunk))!=-1;) {
            if(bytes.size()+n>LIMIT) throw new Dav.Problem("同步文件超出 Kindle 兼容上限");
            if(length>=0 && bytes.size()+n>length) throw new IOException("Invalid shelf length");
            bytes.write(chunk,0,n);
        }
        if(length>=0 && bytes.size()!=length) throw new EOFException("Incomplete shelf");
        return rulesOnly?bytes.rules():bytes.parse();
    }

    private static void check(boolean ok) throws JSONException {
        if(!ok) throw new JSONException("Invalid shelf groups");
    }
    static ShelfDocument parse(String text,boolean local) throws JSONException {
        byte[] raw=local?null:text.getBytes(UTF_8);
        return parse(new StringReader(text),raw,raw==null?0:raw.length);
    }
    private static ShelfDocument parse(Reader reader,byte[] raw,int length) throws JSONException {
        ShelfDocument doc=new ShelfDocument();
        try(JsonReader in=new JsonReader(reader)) {
            if(raw==null) doc.organization(in,true);
            else {
                in.beginObject();
                boolean org=false,rules=false;
                while(in.hasNext()) {
                    String field=in.nextName();
                    if(!org && !rules) doc.locate(raw,length,field.equals("sources"));
                    if(field.equals("organization") && !org) {
                        doc.organization(in,false);
                        org=true;
                    } else if(field.equals("sources") && !rules) {
                        validateSources(in);
                        rules=true;
                    } else throw new JSONException("Invalid shelf field");
                }
                in.endObject();
                check(org && rules);
            }
            check(in.peek()==JsonToken.END_DOCUMENT);
            return doc;
        } catch(IOException|IllegalStateException|NumberFormatException bad) {
            throw new JSONException("Invalid shelf data");
        }
    }
    // The only permitted top-level fields both hold objects. Decode and validate
    // the entire document with JsonReader, using byte offsets only for replay.
    private void locate(byte[] raw,int length,boolean sourcesFirst) throws JSONException {
        int first=opening(raw,length,opening(raw,length,0)+1);
        int split=endOfObject(raw,length,first);
        int second=opening(raw,length,split);
        int end=endOfObject(raw,length,second);
        check((sourcesFirst?end-second:split-first)<=LOCAL_LIMIT);
        original=raw;
        sourceStart=sourcesFirst?first:second;
        sourceEnd=sourcesFirst?split:end;
    }
    private static int opening(byte[] raw,int length,int start) throws JSONException {
        for(int i=start;i<length;i++) if(raw[i]=='{') return i;
        throw new JSONException("Missing shelf object");
    }
    private static int endOfObject(byte[] raw,int length,int start) throws JSONException {
        int depth=0;
        boolean quoted=false;
        for(int i=start;i<length;i++) {
            byte c=raw[i];
            if(quoted && c=='\\') i++;
            else if(c=='"') quoted=!quoted;
            else if(!quoted && c=='{') depth++;
            else if(!quoted && c=='}' && --depth==0) return i+1;
        }
        throw new JSONException("Invalid shelf object");
    }
    private static void validateSources(JsonReader in) throws IOException,JSONException {
        Set<String> urls=new HashSet<>();
        in.beginObject();
        while(in.hasNext()) {
            String url=in.nextName();
            check(urls.add(url) && !GroupData.trim(url).isEmpty() && url.getBytes(UTF_8).length<=4096);
            for(int i=0;i<url.length();i++) check(!Character.isISOControl(url.charAt(i)));
            Set<String> fields=new HashSet<>();
            in.beginObject();
            while(in.hasNext()) {
                String field=in.nextName();
                check(fields.add(field));
                if(field.equals("bookSourceUrl")) check(in.peek()==JsonToken.STRING && url.equals(in.nextString()));
                else if(field.equals("bookSourceName")) check(in.peek()==JsonToken.STRING && !GroupData.trim(in.nextString()).isEmpty());
                else in.skipValue();
            }
            in.endObject();
            check(fields.contains("bookSourceUrl") && fields.contains("bookSourceName"));
        }
        in.endObject();
    }
    private void organization(JsonReader in,boolean local) throws IOException,JSONException {
        Set<String> fields=new HashSet<>();
        in.beginObject();
        while(in.hasNext()) {
            String field=in.nextName();
            check(fields.add(field));
            if(field.equals("groups")) {
                in.beginObject();
                while(in.hasNext()) {
                    String id=in.nextName();
                    check(GroupData.id(id) && !data.groups.containsKey(id));
                    data.groups.put(id,change(in,String.class));
                }
                in.endObject();
            } else if(field.equals("pins")) flags(in,data.pins,local);
            else if(field.equals("members")) {
                in.beginObject();
                while(in.hasNext()) {
                    String group=in.nextName();
                    check(GroupData.id(group) && !data.members.containsKey(group));
                    Map<String,Change<Boolean>> rows=new TreeMap<>();
                    flags(in,rows,local);
                    data.members.put(group,rows);
                }
                in.endObject();
            } else throw new JSONException("Invalid organization field");
        }
        in.endObject();
        check(fields.size()==3 && data.count()<=GroupData.MAX_GROUPS &&
                data.groups.keySet().containsAll(data.members.keySet()));
    }
    private static void flags(JsonReader in,Map<String,Change<Boolean>> rows,boolean local)
            throws IOException,JSONException {
        in.beginObject();
        while(in.hasNext()) {
            String id=in.nextName();
            check(GroupData.bookKey(id,local) && !rows.containsKey(id));
            rows.put(id,change(in,Boolean.class));
        }
        in.endObject();
    }
    static <T> Change<T> change(JsonReader in,Class<T> type) throws IOException,JSONException {
        long revision=0;
        boolean seen=false;
        Object value=null;
        in.beginObject();
        while(in.hasNext()) {
            String key=in.nextName();
            if(key.equals("revision") && revision==0) {
                check(in.peek()==JsonToken.NUMBER);
                String raw=in.nextString();
                revision=Long.parseLong(raw);
                check(revision>0 && Long.toString(revision).equals(raw));
            } else if(key.equals("value") && !seen) {
                seen=true;
                if(type==Boolean.class) {
                    check(in.peek()==JsonToken.BOOLEAN);
                    value=in.nextBoolean();
                } else if(in.peek()==JsonToken.NULL) in.nextNull();
                else {
                    check(in.peek()==JsonToken.STRING);
                    value=in.nextString();
                    check(GroupData.validName((String)value));
                }
            } else throw new JSONException("Invalid change");
        }
        in.endObject();
        check(seen && revision>0);
        return new Change<>(revision,type.cast(value));
    }
    static JSONObject rows(Map<String,? extends Change<?>> changes) throws JSONException {
        JSONObject out=new JSONObject();
        for(String key:changes.keySet()) {
            Change<?> row=changes.get(key);
            out.put(key,new JSONObject().put("revision",row.revision)
                    .put("value",row.value==null?JSONObject.NULL:row.value));
        }
        return out;
    }
    static String encode(GroupData data) throws JSONException,Dav.Problem {
        JSONObject members=new JSONObject();
        for(String key:data.members.keySet()) members.put(key,rows(data.members.get(key)));
        String json=new JSONObject().put("groups",rows(data.groups)).put("members",members)
                .put("pins",rows(data.pins)).toString();
        if(json.getBytes(UTF_8).length>LOCAL_LIMIT) throw new Dav.Problem("分组数据超出 Kindle 的 4 MiB 上限，已保留原记录");
        return json;
    }
    static GroupData group(String text) throws Exception {
        try(JsonReader in=new JsonReader(new StringReader(text))) {
            ShelfDocument doc=new ShelfDocument();
            doc.organization(in,false);
            check(in.peek()==JsonToken.END_DOCUMENT);
            return doc.data;
        }
    }

    Dav.Body originalRules() {
        int count=sourceEnd-sourceStart;
        return new Dav.Body(count,out->out.write(original,sourceStart,count));
    }
    Dav.Body mergeRules(SourceSync sources) throws Exception {
        check(original!=null && sourceEnd>sourceStart);
        return sources==null?null:sources.merge(SourceRule.parse(original,sourceStart,sourceEnd,true));
    }
}
