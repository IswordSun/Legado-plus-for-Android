// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.net.Uri;
import java.io.*;
import java.net.HttpURLConnection;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Immutable originals. Expose a filename only after reading its bytes back.
 * The queue belongs to the shared account, not a particular installation. */
final class DavBooks {
    private static final String OLD_BOOKS="legado/books/";
    private final Dav dav;
    DavBooks(Dav dav) { this.dav=dav; }

    private static void check(boolean ok) throws JSONException {
        if(!ok) throw new JSONException("Invalid WebDAV resource index");
    }
    private static String checked(String name) throws Exception {
        check(!name.isEmpty() && name.getBytes(UTF_8).length<=255 && !name.equals(".") && !name.equals("..") &&
                name.indexOf('/')<0 && name.indexOf('\\')<0 && !name.codePoints().anyMatch(Character::isISOControl));
        Publication.format(name);
        return name;
    }
    private record Index(JSONObject doc,JSONObject books,JSONObject pending,String tag) {}
    private Index index() throws Exception {
        Dav.Snapshot snapshot=dav.get(DavLayout.RESOURCES,true,true);
        JSONObject doc=snapshot==null?DavLayout.document(new JSONObject()).put("pending",new JSONObject()):
                (JSONObject)Dav.parse(snapshot.text);
        check(doc.length()==3 && Integer.valueOf(2).equals(doc.get("version")));
        JSONObject books=doc.getJSONObject("books"), pending=doc.getJSONObject("pending");
        for(Iterator<String> it=books.keys();it.hasNext();) {
            String hash=it.next();
            check(hash.matches("[a-f0-9]{64}") && books.get(hash) instanceof String);
            checked(books.getString(hash));
        }
        for(Iterator<String> it=pending.keys();it.hasNext();) {
            String hash=it.next();
            check(!books.has(hash) && hash.matches("[a-f0-9]{64}") && pending.get(hash) instanceof String &&
                    !pending.getString(hash).isEmpty() && CloudShelf.text(pending.getString(hash),256));
        }
        return new Index(doc,books,pending,snapshot==null?null:snapshot.tag);
    }

    private interface Change { boolean apply(Index index) throws Exception; }
    private void update(Change edit) throws Exception {
        for(int i=0;i<4;i++) {
            Index current=index();
            if(!edit.apply(current)) return;
            byte[] bytes=current.doc.toString().getBytes(UTF_8);
            if(bytes.length>Dav.LIMIT) throw new Dav.Problem("原书索引过大，已保留旧目录");
            try {
                if(dav.put(DavLayout.RESOURCES,current.tag,new Dav.Body(bytes),null)) return;
            } catch(IOException lost) {
                if(i==3 || !Dav.interrupted("PUT book index",lost)) throw lost;
            }
        }
        throw new Dav.Problem("其他设备也在同步原书，请稍后再试");
    }

    void enqueue(JSONObject rows) throws Exception {
        Map<String,String> items=new TreeMap<>();
        for(Iterator<String> it=rows.keys();it.hasNext();) {
            JSONObject row=rows.getJSONObject(it.next()), binding=row.getJSONObject("binding");
            if("local-book".equals(binding.getString("source")))
                items.put(binding.getString("bookUrl").substring(8),row.getString("name"));
        }
        if(items.isEmpty()) return;
        update(idx->{
            int count=idx.pending.length();
            for(Map.Entry<String,String> e:items.entrySet())
                if(!idx.books.has(e.getKey()) && !idx.pending.has(e.getKey())) idx.pending.put(e.getKey(),e.getValue());
            return idx.pending.length()!=count;
        });
    }

    private static String prefix(String title,int max) {
        int end=0,count=0;
        while(end<title.length()) {
            int cp=title.codePointAt(end);
            count+=cp<128?1:cp<2048?2:cp<65536?3:4;
            if(count>max) break;
            end+=Character.charCount(cp);
        }
        return title.substring(0,end);
    }

    // Match android_books.rs, including truncation by UTF-8 bytes instead of UTF-16 units.
    private static String name(String title,String type) {
        StringBuilder s=new StringBuilder();
        title.codePoints().forEach(cp->s.appendCodePoint(Character.isISOControl(cp) || "\\/:*?\"<>|".indexOf(cp)>=0?'_':cp));
        String stem=prefix(s.toString(),225).replaceAll("^[. ]+|[. ]+$","");
        return (stem.isEmpty()?"本地书籍":stem)+"."+type;
    }

    void publish(String hash,File file,String type,String title) throws Exception {
        check(hash.matches("[a-f0-9]{64}"));
        if(index().books.has(hash)) return;
        String ext=Publication.format(type);
        for(String candidate:new String[]{name(title,ext),name(prefix(title,200)+"-"+hash.substring(0,12),ext)}) {
            String path=DavLayout.BOOKS+Uri.encode(candidate);
            boolean existing=false;
            try { existing=!dav.put(path,null,null,file); }
            catch(IOException lost) { if(!Dav.interrupted("PUT original",lost)) throw lost; }
            try {
                if(!dav.verified(path,hash,file.length(),null)) throw new Dav.Problem("未读回原书，稍后重试");
            } catch(Dav.DifferentFile mismatch) {
                if(existing) continue;
                throw mismatch;
            }
            register(hash,candidate);
            return;
        }
        throw new Dav.Problem("原书重名，已保留两个文件");
    }

    // Resolve only through this app's index. Legacy folders, imports made
    // outside the app and other bindings sharing a file are never removed.
    void delete(Set<String> ids) throws Exception {
        update(index->{
            boolean changed=false;
            Map<String,Integer> references=new HashMap<>();
            for(Iterator<String> it=index.books.keys();it.hasNext();)
                references.merge(index.books.getString(it.next()),1,Integer::sum);
            for(JSONObject rows:new JSONObject[]{index.books,index.pending}) {
                for(Iterator<String> it=rows.keys();it.hasNext();) {
                    String hash=it.next();
                    if(!ids.contains(Wire.bindingId("local://"+hash))) continue;
                    if(rows==index.books) {
                        String name=checked(rows.getString(hash));
                        if(references.get(name)==1) dav.deleteOriginal(DavLayout.BOOKS+Uri.encode(name),hash);
                    }
                    it.remove();
                    changed=true;
                }
            }
            return changed;
        });
    }

    private void register(String hash,String file) throws Exception {
        update(idx->{
            if(idx.books.has(hash)) return false;
            idx.books.put(hash,file);
            idx.pending.remove(hash);
            return true;
        });
    }

    private interface Read<T> { T at(String path,String type) throws Exception; }
    private <T> T legacy(String hash,String old,Read<T> read) throws Exception {
        if(old!=null) {
            T result=read.at(OLD_BOOKS+Uri.encode(checked(old)),Publication.format(old));
            if(result!=null) return result;
        }
        for(String type:Publication.TYPES.split("\\|")) {
            T result=read.at(Dav.RESOURCES+hash+"."+type,type);
            if(result!=null) return result;
        }
        return null;
    }

    Books.Book fetch(Books store,Books.Book b) throws Exception {
        if(!b.id.matches("local://[a-f0-9]{64}")) throw new Dav.Problem("只有本地书籍可以下载原文件");
        String hash=b.id.substring(8);
        String file=index().books.optString(hash,"");
        if(!file.isEmpty()) {
            Books.Book book=dav.download(DavLayout.BOOKS+Uri.encode(file),store,b,Publication.format(file));
            if(book!=null) return book;
        }
        Books.Book book=legacy(hash,dav.scalar("book_file_"+hash),(path,type)->dav.download(path,store,b,type));
        if(book==null) throw new Dav.Problem("云端还没有原书，请先在原设备同步书籍文件");
        return book;
    }

    private String stage(String path,String type,String hash,File temp) throws Exception {
        HttpURLConnection c=dav.connect(path);
        try {
            int code=c.getResponseCode();
            if(Dav.missing(c,code)) return null;
            Dav.check(code);
            long size=c.getContentLengthLong(),limit=Publication.fileLimit(type);
            if(code!=200 || size==0 || size>limit) throw new Dav.Problem("旧版原书不完整或超出上限");
            if(temp.getParentFile().getUsableSpace()<=Math.max(0,size)+(8L<<20)) throw new Dav.Problem("迁移原书的临时空间不足");
            MessageDigest digest=TxtIndex.sha256();
            long count=0,next=0;
            try(InputStream in=c.getInputStream();OutputStream out=new FileOutputStream(temp)) {
                byte[] chunk=new byte[65536];
                for(int n;(n=in.read(chunk))!=-1;) {
                    if(count+n>limit) throw new Dav.Problem("旧版原书超出大小上限");
                    if(count>=next) {
                        if(temp.getParentFile().getUsableSpace()<=(8L<<20)) throw new Dav.Problem("迁移原书的临时空间不足");
                        next=count+(1L<<20);
                    }
                    count+=n;
                    digest.update(chunk,0,n);
                    out.write(chunk,0,n);
                }
            }
            if(count==0 || (size>=0 && size!=count) || !Wire.hex(digest.digest()).equals(hash))
                throw new Dav.Problem("旧版原书校验失败，已保留原文件");
            return type;
        } finally { c.disconnect(); }
    }

    private static boolean active(DavAccount account,Context context) {
        DavAccount current=DavAccount.get(context);
        return account.id.equals(current.id) && current.library && (!account.auto || current.auto);
    }

    // Only the serial file worker runs this. Nothing enters the local reader,
    // and interrupted items remain pending on the server for either platform.
    void migrate(Context context,DavAccount account) throws Exception {
        JSONObject queue=index().pending;
        File temp=new File(context.getCacheDir(),"webdav-v2-migration.part");
        Exception failure=null;
        for(Iterator<String> it=queue.keys();it.hasNext();) {
            String hash=it.next();
            if(!active(account,context)) break;
            try {
                String old=dav.scalar("book_file_"+hash);
                String title=queue.getString(hash);
                if(old!=null) {
                    String ext=Publication.format(checked(old));
                    String candidate=name(title,ext), dest=DavLayout.BOOKS+Uri.encode(candidate);
                    if(dav.copy(OLD_BOOKS+Uri.encode(old),dest)) {
                        try {
                            if(dav.verified(dest,hash,Publication.fileLimit(ext),null,false)) {
                                if(!active(account,context)) break;
                                register(hash,candidate);
                                continue;
                            }
                        } catch(Dav.DifferentFile collision) {
                            // Let the ordinary upload path verify V1 and use the alternate filename.
                        }
                    }
                }
                String type=legacy(hash,old,(path,ext)->stage(path,ext,hash,temp));
                if(!active(account,context)) break;
                if(type!=null) publish(hash,temp,type,title);
                else update(idx->idx.pending.remove(hash)!=null);
            } catch(Exception error) {
                if(failure==null) failure=error;
            } finally { temp.delete(); }
        }
        if(failure!=null) throw failure;
    }
}
