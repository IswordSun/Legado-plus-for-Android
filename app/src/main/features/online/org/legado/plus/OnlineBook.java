// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** The shelf stores only a pointer to a complete immutable catalogue.
 * Chapters are independent, atomically published and keyed by URL, not ordinal. */
final class OnlineBook {
    static final int MAX_CHAPTER=2*1024*1024;
    private static final int MAX_TOC=16*1024*1024;
    final String title,source,sourceName,sourceUrl,bookUrl,tocUrl,catalog,coverVersion,coverUrl,coverFallback,coverPlaceholder;
    private final String id;
    private final File directory;
    private final int count;
    private List<String> titles,links;
    private Map<String,Integer> indices;
    private Set<String> pageAliases;
    private final File index;
    private Map<Integer,String> volumes;
    private final BitSet unread;

    OnlineBook(File books,String id,JSONObject row) throws JSONException {
        this.id=id;
        directory=new File(books,Wire.digest(id)+".online");
        title=row.optString("title");
        source=row.getString("source");
        sourceName=row.optString("sourceName");
        sourceUrl=row.getString("sourceUrl");
        coverVersion=row.optString("coverVersion");
        coverUrl=row.optString("coverUrl");
        coverFallback=row.optString("coverFallback");
        coverPlaceholder=row.optString("coverPlaceholder");
        bookUrl=row.getString("bookUrl");
        tocUrl=row.getString("tocUrl");
        count=row.getInt("count");
        catalog=row.getString("catalog");
        unread=decodeUnread(row);
        if(!catalog.matches("[0-9a-f]{64}") || !id.equals("cloud://"+Wire.bindingId(source,bookUrl)))
            throw new JSONException("在线书籍索引无效");
        index=new File(directory,catalog+".toc");
    }
    JSONObject binding() throws JSONException {
        return new JSONObject().put("source",source).put("bookUrl",bookUrl).put("tocUrl",tocUrl);
    }
    static void publish(File path,byte[] data) throws IOException {
        File directory=path.getParentFile();
        if(!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) throw new IOException("无法创建缓存目录");
        File stage=File.createTempFile("online-", ".part",directory);
        try {
            try(FileOutputStream out=new FileOutputStream(stage)) {
                out.write(data);
                out.getFD().sync();
            }
            OnlineRequest.check();
            Files.move(stage.toPath(),path.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { stage.delete(); }
    }
    static byte[] read(File file,int limit) throws IOException {
        try(FileInputStream in=new FileInputStream(file)) {
            long n=in.getChannel().size();
            if(n<=0 || n>limit) throw new IOException("缓存文件大小异常");
            byte[] bytes=new byte[(int)n];
            new DataInputStream(in).readFully(bytes);
            return bytes;
        }
    }
    private void index(JSONArray rows) throws JSONException {
        if(rows.length()!=count || count<1 || count>TxtIndex.MAX_PARTS) throw new JSONException("目录无效");
        List<String> names=new ArrayList<>(count), urls=new ArrayList<>(count);
        Map<String,Integer> ordinals=new HashMap<>();
        volumes=new HashMap<>();
        for(int i=0;i<count;i++) {
            JSONObject row=rows.getJSONObject(i);
            String name=row.getString("name"), link=row.getString("url");
            if(name.trim().isEmpty() || link.isEmpty() || link.getBytes(UTF_8).length>4095 ||
                    ordinals.put(link,i)!=null) throw new JSONException("章节信息无效");
            String volume=row.optString("volume").trim();
            if(!volume.isEmpty()) volumes.put(i,volume);
            names.add(name);
            urls.add(link);
        }
        titles=Collections.unmodifiableList(names);
        links=urls;
        indices=ordinals;
        pageAliases=null;
    }
    void prepare(JSONArray rows) throws JSONException { index(rows); }
    // A serial may have grown since the shelf was saved. Only the
    // original prefix can be installed under the old catalogue signature.
    String originalCatalog(JSONArray rows) throws JSONException,IOException {
        JSONArray original=rows;
        if(rows.length()>count) {
            original=new JSONArray();
            for(int i=0;i<count;i++) original.put(rows.getJSONObject(i));
        }
        String text=original.toString();
        if(!Wire.digest(text).equals(catalog))
            throw new Online.Problem("书源目录已变化，已保留原进度。请稍后重试");
        return text;
    }

    void install(String raw) throws IOException {
        byte[] bytes=raw.getBytes(UTF_8);
        if(bytes.length>MAX_TOC) throw new Online.Problem("目录超过 16 MiB，已保留原书");
        publish(index,bytes);
    }
    void prune() {
        File[] old=directory.listFiles(f->f.getName().endsWith(".toc") && !f.equals(index));
        if(old!=null) for(File previous:old) previous.delete();
    }
    synchronized JSONArray catalogRows() throws IOException {
        try {
            String raw=new String(read(index,MAX_TOC),UTF_8);
            if(!Wire.digest(raw).equals(catalog)) throw new IOException();
            JSONArray rows=new JSONArray(raw);
            if(titles==null) index(rows);
            return rows;
        } catch(IOException | JSONException invalid) {
            throw new Online.Problem("本机目录已损坏，请重新开书并点重试");
        }
    }
    synchronized List<String> titles() throws IOException {
        if(titles==null) catalogRows();
        return titles;
    }
    // An open reader can have a warm table even if the disk copy was lost.
    // Recheck that copy without allocating a second parsed table.
    void checkCatalog() throws IOException {
        synchronized(this) {
            if(titles==null) { titles(); return; }
        }
        try(FileInputStream in=new FileInputStream(index)) {
            java.security.MessageDigest hash=TxtIndex.sha256();
            byte[] block=new byte[32768];
            int size=0;
            for(int n;(n=in.read(block))>=0;) {
                OnlineRequest.check();
                size+=n;
                if(size>MAX_TOC) throw new IOException();
                hash.update(block,0,n);
            }
            if(!catalog.equals(Wire.hex(hash.digest()))) throw new IOException();
        } catch(InterruptedIOException stop) { throw stop; }
        catch(IOException bad) { throw new Online.Problem("本机目录已损坏，请重新开书并点重试"); }
    }
    String link(int i) throws IOException {
        titles();
        if(i<0 || i>=count) throw new Online.Problem("章节不存在");
        return links.get(i);
    }
    int index(String link) throws IOException { titles(); return indices.getOrDefault(link,-1); }
    // Pagination compares HTTP requests. Keep raw URLs untouched for progress,
    // bookmarks and cache keys. Only multi-page chapters need this extra index.
    synchronized boolean hasChapterPage(String key) throws IOException {
        titles();
        if(indices.containsKey(key)) return true;
        if(pageAliases==null) {
            Set<String> aliases=new HashSet<>();
            for(String link:links) {
                if(link.indexOf('#')<0 && link.indexOf(',')<0) continue;
                String alias=OnlineRequest.pageKey(link);
                if(!link.equals(alias)) aliases.add(alias);
            }
            pageAliases=aliases;
        }
        return pageAliases.contains(key);
    }

    // The reader loads the title table on its I/O thread before showing marks.
    synchronized String loadedLink(int i) {
        if(links==null || i<0 || i>=count) throw new IllegalStateException("章节尚未加载");
        return links.get(i);
    }
    synchronized int loadedIndex(String link) { return indices==null?-1:indices.getOrDefault(link,-1); }

    synchronized List<String> loadedTitles() { return titles; }
    synchronized String volumeAt(int i) { return volumes==null?null:volumes.get(i); }

    // The bitmap and its catalogue digest are committed in the same shelf row.
    // Ordinals are meaningful only inside that immutable snapshot.
    private BitSet decodeUnread(JSONObject row) {
        String encoded=row.optString("newChapters");
        if(!encoded.isEmpty() && encoded.length()<=4096) try {
            BitSet bits=BitSet.valueOf(android.util.Base64.decode(encoded,android.util.Base64.NO_WRAP));
            if(bits.length()<=count) return bits;
        } catch(IllegalArgumentException malformed) { /* treat stale metadata as empty */ }
        return new BitSet();
    }
    private static void storeUnread(JSONObject row,BitSet bits) throws JSONException {
        if(bits.isEmpty()) row.remove("newChapters");
        else row.put("newChapters",android.util.Base64.encodeToString(bits.toByteArray(),android.util.Base64.NO_WRAP));
    }
    synchronized int unreadCount() { return unread.cardinality(); }
    synchronized boolean isNew(int position) { return position>=0 && unread.get(position); }
    void migrateUpdates(OnlineBook old,JSONObject row) throws JSONException {
        for(int i=0;i<count;i++) {
            int from=old.loadedIndex(links.get(i));
            unread.set(i,from<0 || old.isNew(from));
        }
        storeUnread(row,unread);
    }
    BitSet currentUnread(Context c) throws IOException {
        android.content.SharedPreferences shelf=c.getSharedPreferences("books-v1",0);
        synchronized(shelf) {
            requireCurrent(c);
            try { return decodeUnread(new JSONObject(shelf.getString(id,"{}"))); }
            catch(JSONException bad) { throw new Online.Problem("无法读取更新记录"); }
        }
    }
    // Only invoked on a successful foreground draw. The queue and cache scans
    // can fetch the same chapter without consuming this notification.
    void displayed(Context c,int position) {
        if(!isNew(position)) return;
        android.content.SharedPreferences shelf=c.getSharedPreferences("books-v1",0);
        synchronized(shelf) {
            try {
                JSONObject row=new JSONObject(shelf.getString(id,"{}"));
                if(!catalog.equals(row.optString("catalog"))) return;
                BitSet bits=decodeUnread(row);
                bits.clear(position);
                storeUnread(row,bits);
                synchronized(this) { unread.clear(position); }
                shelf.edit().putString(id,row.toString()).apply();
            } catch(JSONException changed) { /* never replace a malformed shelf entry */ }
        }
    }

    private static String cached(File cache) {
        if(cache.isFile()) {
            try {
                byte[] data=read(cache,MAX_CHAPTER+64);
                if(data.length>64) {
                    String value=UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data,64,data.length-64)).toString();
                    if(value.indexOf(0)<0 && !value.trim().isEmpty() &&
                            Wire.digest(value).equals(new String(data,0,64,UTF_8))) return value;
                }
            } catch(IOException ignored) { /* A partial cache is never used as the original text. */ }
        }
        return null;
    }

    // One producer per file across separate reader and queue Book instances.
    // A waiting reader can take over if the previous producer was cancelled.
    private static final ConcurrentMap<File,CountDownLatch> pending=new ConcurrentHashMap<>();
    static void acquire(File cache) throws IOException {
        CountDownLatch mine=new CountDownLatch(1);
        for(;;) {
            OnlineRequest.check();
            CountDownLatch old=pending.putIfAbsent(cache,mine);
            if(old==null) return;
            try { old.await(); }
            catch(InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("已取消等待");
            }
        }
    }
    static void release(File cache) { pending.remove(cache).countDown(); }

    File chapterFile(String url) { return new File(directory,Wire.digest(url)+".txt"); }

    // Cheap shelf filter. Only the export pass validates chapters against the current TOC.
    boolean hasCachedText() {
        try(var chapters=Files.newDirectoryStream(directory.toPath(),"*.txt")) {
            return chapters.iterator().hasNext();
        } catch(IOException | java.nio.file.DirectoryIteratorException unavailable) {
            return false;
        }
    }

    // Before the access flag was checked, a two-paragraph web preview had a
    // valid text checksum too. Only revalidate that legacy cache shape, never
    // classify a chapter by length or modify the files on a failed refresh.
    private boolean needsAccessCheck(String url,String value) {
        if(value.length()>768 || !url.contains("/reader/")) return false;
        boolean special=false;
        for(int i=0;i<value.length() && !special;i++) special=OnlineFont.special(value.charAt(i));
        if(!special || value.getBytes(UTF_8).length>768 || !OnlineRequest.readerPage(url)) return false;
        int lines=0;
        for(String line:value.split("\n")) if(!line.trim().isEmpty()) lines++;
        if(lines!=2) return false;
        JSONObject meta=visualData(url,value);
        return meta!=null && meta.has("webFontHash") && !meta.optBoolean("accessChecked");
    }

    private String usable(File cache,String url) {
        String text=cached(cache);
        return text!=null && needsAccessCheck(url,text)?null:text;
    }

    String read(Context c,int chapter,boolean network) throws IOException {
        String url=link(chapter);
        File cache=chapterFile(url);
        String value=usable(cache,url);
        if(!network || value!=null && !pending.containsKey(cache)) return value;
        acquire(cache);
        try {
            value=usable(cache,url);
            if(value!=null) return value;
            JSONObject chapterData=new Online(c).chapter(this,url);
            value=chapterData.optString("text");
            synchronized(c.getSharedPreferences("books-v1",0)) {
                requireCurrent(c);
                storeChapter(url,chapterData);
            }
            return value;
        } finally { release(cache); }
    }

    void storeChapter(String url,JSONObject chapterData) throws IOException {
        String value=chapterData.optString("text");
        String hash=Wire.digest(value);
        publish(chapterFile(url),(hash+value).getBytes(UTF_8));
        try { saveVisual(url,hash,chapterData); }
        catch(IOException unavailable) { visual(url).delete(); }
    }

    void requireCurrent(Context c) throws IOException {
        OnlineRequest.check();
        String row=c.getSharedPreferences("books-v1",0).getString(id,null);
        try {
            if(row!=null && catalog.equals(new JSONObject(row).optString("catalog"))) return;
        } catch(JSONException ignored) {}
        throw new Online.Problem("书籍或目录已变更，请重新打开");
    }

    private void saveVisual(String url,String hash,JSONObject fresh) throws IOException {
        // Even an empty object distinguishes checked text from a pre-illustration cache.
        String json=fresh.optJSONObject("meta").toString();
        publish(visual(url),(hash+Wire.digest(json)+json).getBytes(UTF_8));
    }

    boolean refreshVisual(Context c,int chapter) throws IOException {
        String url=link(chapter),value=read(c,chapter,false);
        if(value==null) return false;
        JSONObject fresh=new Online(c).chapter(this,url);
        if(!value.equals(fresh.optString("text")) || !value.equals(read(c,chapter,false))) return false;
        synchronized(c.getSharedPreferences("books-v1",0)) {
            requireCurrent(c);
            saveVisual(url,Wire.digest(value),fresh);
        }
        return true;
    }

    private File visual(String url) { return new File(directory,Wire.digest(url)+".visual"); }
    File image(String key) { return new File(directory,key+".pic"); }

    boolean hasTextFile(int chapter) throws IOException {
        String url=link(chapter);
        File cache=chapterFile(url);
        if(!cache.exists()) return false;
        // An intact pre-upgrade preview is pending a check, not a damaged download.
        String text=cached(cache);
        return text==null || !needsAccessCheck(url,text);
    }

    JSONObject document(Context c,int chapter) throws IOException {
        return metadata(c,chapter,read(c,chapter,true));
    }

    private JSONObject visualData(String url,String value) {
        File extra=visual(url);
        JSONObject doc=null;
        if(extra.isFile()) {
            try {
                byte[] bytes=read(extra,2*1024*1024);
                if(bytes.length>128) {
                    String json=new String(bytes,128,bytes.length-128,UTF_8);
                    if((Wire.digest(value)+Wire.digest(json)).equals(new String(bytes,0,128,UTF_8)))
                        doc=new JSONObject(json);
                }
            } catch(IOException | JSONException damaged) { /* Keep the verified prose readable. */ }
        }
        return doc;
    }

    JSONObject metadata(Context c,int chapter,String value) throws IOException {
        JSONObject doc=visualData(link(chapter),value);
        try {
            if(doc==null) doc=new JSONObject().put("canRefresh",true);
            else if(doc.has("illustrations") && OnlineArt.changed(c,this,doc)) {
                // Keep matching footnotes, but never resolve old image URLs in a new scope.
                doc.remove("illustrations");
                doc.remove("headers");
                doc.remove("account");
                doc.put("canRefresh",true);
            }
            return doc.put("text",value);
        }
        catch(JSONException invalid) { throw new IOException(invalid); }
    }
    void discard() { Publication.delete(directory); }
}
