// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The public ID is computed from the original bytes. The private index is disposable. */
final class Books {
    static final class Book {
        final String id, title, author, intro, format;
        final boolean rich;
        private final int[] spines;
        private final java.util.BitSet fixedPages = new java.util.BitSet();

        int spine(int i) {
            return i < 0 || i >= count ? -1 : spines == null ? i : spines[i];
        }

        int logical(int spine) {
            if (spine < 0) return -1;
            if (spines == null) return spine < count ? spine : -1;
            int at = java.util.Arrays.binarySearch(spines, spine);
            if (at >= 0) return at;
            // A separate title sheet and its following prose now open together.
            int next = -at - 1;
            return next < count && spines[next] == spine + 1 ? next : -1;
        }

        boolean fixed(int i) { return i >= 0 && fixedPages.get(i); }
        boolean pdf() { return "pdf".equals(format); }
        boolean sheets() { return pdf() || "cbz".equals(format); }
        boolean allFixed() { return fixedPages.nextClearBit(0)>=linearCount; }
        final int chapter, percent, count, linearCount;
        // "opened" also orders fresh local imports. Only lastOpened goes to WebDAV.
        final long opened, lastOpened;
        final boolean cloud, kindle, temporary;
        private final String cacheId;
        // Empty means known absent. Null means an older import still needs a metadata lookup.
        final String embeddedCover;

        final OnlineBook online;
        // Set by the account's shelf projection only. Marks always use id.
        String groupIdentity;
        long displayOpened;
        int cloudState; // Projection only: 0 unread, 1 reading, 2 finished, 3 conflict.
        JSONObject binding() throws JSONException { return online==null ? Wire.binding(id) : online.binding(); }

        String address(int chapter) throws IOException {
            return online==null ? id + "/" + spine(chapter) : online.link(chapter);
        }

        int markIndex(Marks.Entry mark) {
            return online==null ? logical(mark.index) : online.loadedIndex(mark.chapter);
        }

        private Book(String id, JSONObject row, File books) throws JSONException {
            this(id,row,books,null);
        }
        private Book(String id,JSONObject row,File books,OnlineBook prepared) throws JSONException {
            this.id = id;
            title = row.getString("title");
            author = row.optString("author");
            intro = row.optString("intro");
            count = row.getInt("count");
            if (count < 1 || count > TxtIndex.MAX_PARTS) throw new JSONException("无效目录");
            linearCount = row.optInt("linearCount", count);
            if (linearCount < 1 || linearCount > count) throw new JSONException("无效正文目录");
            chapter = Math.max(0, Math.min(count - 1, row.optInt("chapter")));
            percent = Math.max(0, Math.min(100, row.optInt("percent")));
            opened = row.optLong("opened");
            lastOpened = row.optLong("lastOpened", percent > 0 ? opened : 0);
            displayOpened = lastOpened;
            cloud = false;
            format = row.optString("format", "txt");
            online = prepared!=null ? prepared : format.equals("online") ? new OnlineBook(books,id,row) : null;
            kindle = online!=null || row.optInt("txtIndex") == 2 && id.startsWith("local://");
            rich = online==null && !format.equals("txt");
            if (rich && (!kindle || !format.matches(Publication.TYPES))) throw new JSONException("无效格式");
            JSONArray map = row.optJSONArray("spines");
            spines = map == null ? null : new int[count];
            if (map != null) for (int i = 0; i < count; i++) {
                int n = map.getInt(i);
                if (n < i || n >= 16384 || (i > 0 && n <= spines[i-1])) throw new JSONException("目录顺序异常");
                spines[i] = n;
            }
            JSONArray fixed = row.optJSONArray("fixed");
            if (sheets()) fixedPages.set(0,count);
            if (fixed != null) for (int i = 0; i < fixed.length(); i++) {
                int page = fixed.getInt(i);
                if (page < 0 || page >= count) throw new JSONException("无效页码");
                fixedPages.set(page);
            }
            embeddedCover = row.optString("embeddedCover", null);
            cacheId = row.optString("cacheId");
            temporary = kindle && !cacheId.isEmpty();
        }

        private Book(String id, String title, String author, long opened) {
            this.id = id;
            this.title = title;
            this.author = author;
            intro = "";
            this.opened = opened;
            this.lastOpened = opened;
            displayOpened = opened;
            linearCount = count = chapter = percent = 0;
            cloud = true;
            format = "";
            spines = null;
            rich = false;
            kindle = false;
            online = null;
            temporary = false;
            cacheId = "";
            embeddedCover = "";
        }
    }

    static Book cloud(String id, String title, String author, long opened) {
        return new Book(id, title, author, opened);
    }

    private final Context app;
    private final ContentResolver resolver;
    private final SharedPreferences shelf, home;
    private final File directory;
    private final Publication publications;
    private File publication(Book b) { return file(b.id, ".publication"); }

    Books(Context c) {
        app = c.getApplicationContext();
        publications = new Publication(c);
        resolver = c.getContentResolver();
        shelf = c.getSharedPreferences("books-v1", Context.MODE_PRIVATE);
        home = c.getSharedPreferences("home", Context.MODE_PRIVATE);
        directory = c.getDir("books", Context.MODE_PRIVATE);
    }

    void observe(SharedPreferences.OnSharedPreferenceChangeListener listener, boolean active) {
        if (active) shelf.registerOnSharedPreferenceChangeListener(listener);
        else shelf.unregisterOnSharedPreferenceChangeListener(listener);
    }

    Book local(String id) {
        String raw=shelf.getString(id,null);
        if(raw==null) return null;
        try { return new Book(id,new JSONObject(raw),directory); }
        catch(JSONException bad) { return null; }
    }

    List<Book> list() {
        List<Book> result = new ArrayList<>();
        for (Map.Entry<String, ?> entry : shelf.getAll().entrySet()) {
            try {
                result.add(new Book(entry.getKey(), new JSONObject(entry.getValue().toString()), directory));
            } catch (JSONException ignored) {
                // One incomplete record must not make the rest of the shelf inaccessible.
            }
        }
        result.sort((a, b) -> Long.compare(b.opened, a.opened));
        return result;
    }

    private File file(String id, String suffix) {
        return new File(directory, Wire.digest(id) + suffix);
    }

    private File index(Book b) { return file(b.id, b.kindle ? ".v2" : ""); }

    File cover(Book b) throws IOException {
        if (!b.rich) return null;
        File folder = publication(b);
        String name = b.embeddedCover;
        if (name == null) {
            String key = "embedded-cover:" + b.id;
            name = home.getString(key, null);
            if (name == null) {
                name = Publication.meta(folder).optString("cover");
                home.edit().putString(key, name).apply();
            }
        }
        if (!name.matches("[a-f0-9]{32}[.](jpg|png)")) return null;
        File image = new File(folder, "reader/cache/covers/" + name);
        return image.isFile() ? image : null;
    }

    File original(Book b) {
        if (!b.kindle || b.online!=null) return null;
        File raw = b.rich ? Publication.original(publication(b), b.format) : file(b.id, ".txt");
        return raw.isFile() && raw.canRead() ? raw : null;
    }

    private String filename(Uri uri) {
        String name = uri.getLastPathSegment();
        if ("content".equals(uri.getScheme())) {
            try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) name = c.getString(0);
            }
        }
        if (name != null && name.lastIndexOf('.') > 0) return name;
        String mime = resolver.getType(uri);
        String ext = "application/epub+zip".equals(mime) ? ".epub" :
                     "application/x-mobipocket-ebook".equals(mime) ? ".mobi" :
                     "application/vnd.amazon.ebook".equals(mime) ? ".azw3" :
                     "application/pdf".equals(mime) ? ".pdf" :
                     "application/vnd.comicbook+zip".equals(mime) || "application/x-cbz".equals(mime) ? ".cbz" :
                     "text/html".equals(mime) ? ".html" :
                     "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equals(mime) ? ".docx" :
                     "application/rtf".equals(mime) || "text/rtf".equals(mime) ? ".rtf" :
                     "application/x-fictionbook+xml".equals(mime) ? ".fb2" : ".txt";
        return (name == null || name.isEmpty() ? "未命名书籍" : name) + ext;
    }

    Book add(Uri uri) throws IOException {
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开文件");
            return addNamed(raw, filename(uri));
        } catch (SecurityException denied) {
            throw new IOException("无法读取，请重新选择文件", denied);
        }
    }

    Book addNamed(InputStream raw, String name) throws IOException {
        String type = Publication.format(name);
        String title = name.replaceFirst(Publication.SUFFIXES + "$", "").trim();
        if (title.isEmpty()) title = "未命名书籍";
        return type.equals("txt") ? importFile(raw, null, title, "", false)
                : importRich(raw, null, title, "", false, type);
    }

    // The caller owns the response stream. Never publish unverified cloud bytes.
    Book addCloud(InputStream raw, String id, String title, String author) throws IOException {
        return addCloud(raw, id, title, author, false);
    }

    Book addCloud(InputStream raw, String id, String title, String author, boolean temporary) throws IOException {
        return addCloud(raw, id, title, author, temporary, "txt");
    }

    Book addCloud(InputStream raw, String id, String title, String author, boolean temporary, String type)
            throws IOException {
        if (id == null || !id.matches("local://[0-9a-f]{64}")) throw new IOException("无效的云端书籍标识");
        if (!Publication.format(type).equals(type)) throw new IOException("无效格式");
        if (!type.equals("txt")) return importRich(raw, id, title, author, temporary, type);
        return importFile(raw, id, title, author, temporary);
    }

    private Book importRich(InputStream raw, String expected, String title, String author,
                            boolean temporary, String type) throws IOException {
        File stage = Files.createTempDirectory(directory.toPath(), "import-").toFile();
        try {
            String id = Publication.copy(stage, raw, type);
            if (expected != null && !expected.equals(id)) throw new Publication.Problem("云端原书校验失败，已取消导入");
            publications.inspect(stage, type, id, title);
            JSONObject meta = Publication.meta(stage);
            JSONArray items = meta.getJSONArray("chapters"), pages = meta.optJSONArray("fixed");
            JSONArray map = new JSONArray(), fixed = new JSONArray();
            boolean merged = false;
            for (int i = 0; i < items.length(); i++) {
                JSONObject chapter = items.getJSONObject(i);
                String url = chapter.getString("url");
                if (!url.startsWith(id + "/")) throw new IOException("目录地址无效");
                int spine = Integer.parseInt(url.substring(id.length() + 1));
                map.put(spine);
                merged |= spine != i;
                if (chapter.optBoolean("fixedPage") || (pages != null && !pages.isNull(spine))) fixed.put(i);
            }
            if (expected == null || title.isEmpty()) title = meta.optString("title", title);
            if (author.isEmpty()) author = meta.optString("author");
            synchronized (shelf) {
                String existing = shelf.getString(id, null);
                JSONObject row = existing == null ? new JSONObject().put("title", title).put("author", author)
                        .put("opened", expected == null ? System.currentTimeMillis() : 0)
                        .put("lastOpened", home.getLong("saved-opened:" + id, 0))
                        .put("chapter", home.getInt("saved-chapter:" + id, 0))
                        .put("percent", home.getInt("saved-percent:" + id, 0)) : new JSONObject(existing);
                Book old = existing == null ? null : new Book(id, row, directory);
                if (old != null && !old.format.equals(type)) throw new IOException("原书格式不匹配");
                storeIntro(row,meta);
                row.put("format", type).put("txtIndex", 2).put("count", items.length())
                        .put("linearCount", meta.optInt("linearChapterCount", items.length()))
                        .put("embeddedCover", meta.optString("cover"))
                        .put("spines", merged ? map : null).put("fixed", fixed.length() == 0 ? null : fixed);
                if (temporary && (old == null || old.temporary)) row.put("cacheId", UUID.randomUUID().toString());
                else row.remove("cacheId");
                Book b = new Book(id, row, directory);
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("导入已取消");
                File dest = publication(b);
                if (old == null || original(old) == null || !new File(dest, "meta.json").isFile()) {
                    if (dest.exists()) Publication.delete(dest);
                    publishFile(stage, dest);
                }
                if (!shelf.edit().putString(id, row.toString()).commit()) throw new IOException("无法保存书籍信息");
                return b;
            }
        } catch (JSONException | NumberFormatException invalid) {
            throw new IOException("书籍信息无效", invalid);
        } finally { Publication.delete(stage); }
    }

    interface SearchSession extends AutoCloseable {
        JSONObject page(int index) throws IOException;
        boolean closed();
        @Override void close();
    }

    SearchSession openSearch(Book b) throws IOException {
        return publications.openSearch(publication(b),b);
    }

    JSONObject pdfHit(Book b,ReaderFind.Hit hit) throws IOException {
        return publications.pdfHit(publication(b),b,hit,home.getBoolean("crop:"+b.id,false));
    }

    // Metadata and prose must be from the same cached chapter. A preview or
    // search may never fall through to the online reader's network fetch.
    JSONObject cachedPage(Book b,int index) throws IOException {
        if(b.online==null) return b.rich?page(b,index):null;
        String text=b.online.read(app,index,false);
        return text==null?null:b.online.metadata(app,index,text);
    }

    JSONObject page(Book b, int index) throws IOException {
        return page(b,index,800,1200,false);
    }

    JSONObject page(Book b, int index, int width, int height, boolean single) throws IOException {
        if(b.online!=null) return b.online.document(app,index);
        return publications.page(publication(b), b, index, width, height, single,
                b.sheets() && home.getBoolean("crop:"+b.id,false));
    }

    JSONArray navigation(Book b) throws IOException {
        return b.rich ? Publication.navigation(publication(b), b) : new JSONArray();
    }

    int[] depths(Book b) throws IOException {
        int[] result = new int[b.count];
        JSONArray items = navigation(b);
        for (int i = items.length() - 1; i >= 0; i--) {
            JSONObject item = items.optJSONObject(i);
            int index = item.optInt("chapter", -1);
            if (index >= 0 && index < result.length) result[index] = item.optInt("depth");
        }
        return result;
    }

    private Book importFile(InputStream raw, String expected, String title, String author, boolean temporary)
            throws IOException {
        File original = File.createTempFile("txt", ".part", directory);
        try {
            TxtIndex.Source source = new TxtIndex.Source(raw, original, expected);
            File tmp = File.createTempFile("book", ".part", directory);
            try {
                TxtIndex index = source.build(original, tmp);
                return publish(source.id, title, author, tmp, original, index, expected != null, temporary);
            } finally {
                tmp.delete();
            }
        } finally {
            original.delete();
        }
    }

    // The parser supplies plain text, bounded to the same byte limit as Kindle.
    // A partial response (notably a cloud binding) has no authority to erase it.
    private static void storeIntro(JSONObject row,JSONObject info) throws JSONException {
        if (info.opt("intro") instanceof String value && value.length() <= 2048 &&
                !value.trim().isEmpty() && value.getBytes(StandardCharsets.UTF_8).length <= 2048)
            row.put("intro",value.trim());
    }

    static void describeOnline(JSONObject row,JSONObject info) throws JSONException {
        if (!row.optString("source").equals(info.optString("source")) ||
                !row.optString("bookUrl").equals(info.optString("bookUrl"))) row.remove("intro");
        storeIntro(row,info);
        for(String key:new String[]{"source","sourceName","sourceUrl","coverVersion","bookUrl","tocUrl","author","coverUrl","coverFallback","coverPlaceholder"})
            row.put(key,info.optString(key));
        row.put("title",info.getString("name")).put("format","online");
    }
    // Merge just this field into the latest row, preserving concurrent reading
    // and download updates. Never recreate a removed book or replace an edition.
    void saveIntroduction(Book expected,JSONObject detail) throws IOException,JSONException {
        synchronized(shelf) {
            JSONObject row=new JSONObject(shelf.getString(expected.id,"{}"));
            if(!"online".equals(row.optString("format")) ||
                    !expected.online.source.equals(row.optString("source")) ||
                    !expected.online.bookUrl.equals(row.optString("bookUrl")) ||
                    !expected.online.catalog.equals(row.optString("catalog")) ||
                    !expected.title.equals(row.optString("title")) || !expected.author.equals(row.optString("author")))
                throw new Online.Problem("书架已更新，请重新查看");
            if(!row.optString("intro").isEmpty()) return;
            storeIntro(row,detail);
            if(row.optString("intro").isEmpty()) throw new Online.Problem("书源没有提供简介");
            OnlineRequest.check();
            publishOnline(shelf.edit().putString(expected.id,row.toString()));
        }
    }
    Book edition(String id,JSONObject row) throws JSONException { return new Book(id,row,directory); }

    // SourceSwitch has both editions locked and verified. The new catalogue
    // and text are on disk before a shelf pointer or a reading position moves.
    Book commitEdition(Book target,JSONObject row,int index,int offset,int percent,Book batchOrigin) throws IOException {
        try {
            long now=System.currentTimeMillis();
            // Changing several sources is shelf maintenance, not several book opens.
            row.put("chapter",index).put("percent",percent)
                    .put("opened",batchOrigin==null?now:batchOrigin.opened)
                    .put("lastOpened",batchOrigin==null?now:Math.max(batchOrigin.lastOpened,target.lastOpened));
            Book ready=new Book(target.id,row,directory,target.online);
            String prior=shelf.getString(target.id,null);
            SharedPreferences.Editor change=shelf.edit().putString(target.id,row.toString());
            if(!change.commit()) {
                // Failed disk commits still change SharedPreferences in memory.
                shelf.edit().putString(target.id,prior).apply();
                throw new Online.Problem("无法保存更换后的书籍");
            }
            SharedPreferences.Editor location=home.edit().putInt("offset:"+target.id,offset);
            if(batchOrigin==null) location.putString("last",target.id).putLong("last-user-open",now);
            else if(batchOrigin.id.equals(home.getString("last",""))) location.putString("last",target.id);
            location.apply();
            target.online.prune();
            return ready;
        } catch(JSONException invalid) { throw new Online.Problem("目标版本的书籍信息有误"); }
    }

    interface OnlineCommit {
        void publish(Book book,SharedPreferences.Editor change) throws IOException;
    }
    static void publishOnline(SharedPreferences.Editor change) throws IOException {
        if(!change.commit()) throw new Online.Problem("无法保存书架信息");
    }
    Book addOnline(String id, JSONObject info, JSONArray chapters) throws IOException {
        return addOnline(id,info,chapters,null);
    }
    Book addOnline(String id,JSONObject info,JSONArray chapters,OnlineCommit commit) throws IOException {
        return saveOnline(id,info,chapters,null,null,commit);
    }
    Book refreshOnline(Book expected,JSONArray chapters,String visible) throws IOException {
        return saveOnline(expected.id,null,chapters,expected,visible,null);
    }
    private Book saveOnline(String id,JSONObject info,JSONArray chapters,Book expected,String visible,
                            OnlineCommit commit) throws IOException {
        try {
            String raw=chapters.toString();
            String signature=Wire.digest(raw);
            synchronized(shelf) {
                JSONObject row=new JSONObject(shelf.getString(id,"{}"));
                Book previous=row.has("catalog")?new Book(id,row,directory):null;
                if(expected!=null) {
                    if(previous==null || previous.online==null || !previous.online.catalog.equals(expected.online.catalog)
                            || !previous.online.tocUrl.equals(expected.online.tocUrl))
                        throw new Online.Problem("书架或目录已变化，请重新打开");
                    if(signature.equals(previous.online.catalog)) {
                        previous.online.titles();
                        return previous;
                    }
                } else {
                    if(previous==null) row.put("opened",System.currentTimeMillis()).put("lastOpened",0);
                    describeOnline(row,info);
                }
                row.put("count",chapters.length()).put("catalog",signature);
                OnlineBook next=new OnlineBook(directory,id,row);
                next.prepare(chapters);
                if(previous!=null && !signature.equals(previous.online.catalog)) {
                    try { previous.online.titles(); }
                    catch(Online.Problem damaged) {
                        previous.online.install(previous.online.originalCatalog(chapters));
                    }
                    int moved=next.index(previous.online.link(previous.chapter));
                    if(moved<0) throw new Online.Problem("新目录中找不到原阅读章节，已保留原目录");
                    if(visible!=null && next.index(visible)<0)
                        throw new Online.Problem("当前章节已从书源移除，已保留原目录");
                    next.migrateUpdates(previous.online,row);
                    row.put("chapter",moved);
                    if(previous.percent>0 && !(previous.percent==100 && moved+1==chapters.length())) {
                        double fraction=Math.max(0,Math.min(1,previous.percent*previous.count/100.0-previous.chapter));
                        row.put("percent",Math.max(1,Math.min(99,(int)(100*(moved+fraction)/chapters.length()))));
                    }
                }
                next.install(raw);
                OnlineRequest.check();
                if(previous!=null && !signature.equals(previous.online.catalog))
                    OfflineQueue.get(app).beforeCatalogChange(previous);
                Book b=new Book(id,row,directory,next);
                SharedPreferences.Editor change=shelf.edit().putString(id,row.toString());
                if(commit==null) publishOnline(change);
                else commit.publish(b,change);
                next.prune();
                return b;
            }
        } catch(JSONException invalid) { throw new Online.Problem("在线书籍信息或目录不完整"); }
    }

    boolean retireBundledText(String id,java.util.concurrent.Executor io) {
        synchronized(shelf) {
            if(!shelf.contains(id)) return false;
            // Hide before the first shelf projection. Only discard the generated index.
            shelf.edit().remove(id).apply();
            io.execute(()->file(id,"").delete());
            return true;
        }
    }

    Book addText(String id, String title, String author, String text) throws IOException {
        if (id == null || id.isEmpty() || id.startsWith("local://")) throw new IOException("无效的图书标识");
        File tmp = File.createTempFile("book", ".part", directory);
        try {
            TxtIndex index = TxtIndex.index(new StringReader(text), tmp, id);
            return publish(id, title, author, tmp, null, index, false, false);
        } finally {
            tmp.delete();
        }
    }

    private static void publishFile(File tmp, File dest) throws IOException {
        Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private Book publish(String id, String title, String author, File tmp, File original,
                         TxtIndex index, boolean remote, boolean temporary) throws IOException {
        synchronized (shelf) {
            try {
                String existing = shelf.getString(id, null);
                JSONObject row = existing == null ? new JSONObject().put("title", title).put("author", author)
                        .put("opened", remote ? 0 : System.currentTimeMillis())
                        .put("lastOpened", home.getLong("saved-opened:" + id, 0))
                        .put("chapter", home.getInt("saved-chapter:" + id, 0))
                        .put("percent", home.getInt("saved-percent:" + id, 0)) : new JSONObject(existing);
                Book previous = existing == null ? null : new Book(id, row, directory);
                if (previous != null && index(previous).isFile() && original == null) return previous;
                if (original != null) row.put("txtIndex", 2);
                // Concurrent reads cannot downgrade a downloaded or imported copy.
                // A new lease also invalidates cleanup planned for an older download.
                if (temporary && (previous == null || previous.temporary)) row.put("cacheId", UUID.randomUUID().toString());
                else row.remove("cacheId");
                row.put("count", index.titles.size());
                boolean migrate = original != null && previous != null && !previous.kindle && index(previous).isFile();
                int offset = home.getInt("offset:" + id, 0);
                if (migrate) {
                    int[] target = index.relocate(legacyByte(previous, offset));
                    row.put("chapter", target[0]);
                    String text = read(tmp, index.titles.size(), target[0]);
                    TxtPosition p = new TxtPosition(id, target[0], index.titles.get(target[0]), text);
                    offset = Math.max(0, p.offset(target[1]));
                }
                Book book = new Book(id, row, directory);
                if (Thread.currentThread().isInterrupted()) throw new IOException("导入已取消");
                if (original != null) publishFile(original, file(id, ".txt"));
                publishFile(tmp, index(book));
                // Legacy files lack raw bytes and used a different chapter table.
                // Leave them intact until a verified original has been indexed.
                if (migrate) home.edit().putInt("offset:" + id, offset).apply();
                if (!shelf.edit().putString(id, row.toString()).commit()) throw new IOException("无法保存书籍信息");
                if (migrate) index(previous).delete();
                return book;
            } catch (JSONException invalid) {
                throw new IOException("书籍信息无效", invalid);
            }
        }
    }

    private long legacyByte(Book b, int offset) throws IOException {
        String text = read(b, b.chapter);
        String heading = chapters(b).get(b.chapter);
        int end = text.indexOf('\n');
        int hidden = end >= 0 && text.substring(0, end).replace('　', ' ').trim().equals(heading) ? end + 1 : 0;
        int at = offset <= 0 ? 0 : hidden + Math.min(offset, text.length() - hidden);
        if (at < text.length() && Character.isLowSurrogate(text.charAt(at))) at--;
        try (RandomAccessFile in = new RandomAccessFile(index(b), "r")) {
            in.seek(in.length() - 8L * (b.count + 1 - b.chapter));
            return in.readLong() + text.substring(0, at).getBytes(StandardCharsets.UTF_8).length;
        }
    }

    List<String> chapters(Book b) throws IOException {
        if (b.online!=null) return b.online.titles();
        if (b.rich) return Publication.titles(publication(b), b);
        try (RandomAccessFile in = new RandomAccessFile(index(b), "r")) {
            in.seek(in.length() - 8);
            in.seek(in.readLong());
            List<String> result = new ArrayList<>(b.count);
            for (int i = 0; i < b.count; i++) result.add(in.readUTF());
            return result;
        }
    }

    JSONObject openingPage(Book b,int chapter) throws IOException {
        return b.rich?Publication.openingPage(publication(b),chapter):cachedPage(b,chapter);
    }

    String read(Book b, int chapter) throws IOException {
        if (b.online!=null) return b.online.read(app,chapter,true);
        if (b.rich) return page(b, chapter).optString("text");
        return read(index(b), b.count, chapter);
    }

    private static String read(File source, int count, int chapter) throws IOException {
        if (chapter < 0 || chapter >= count) throw new IOException("章节不存在");
        try (RandomAccessFile in = new RandomAccessFile(source, "r")) {
            in.seek(in.length() - 8L * (count + 1 - chapter));
            long start = in.readLong(), size = in.readLong() - start;
            if (start < 0 || size < 1 || size > 128 * 1024L) throw new IOException("目录损坏，请重新导入");
            byte[] data = new byte[(int) size];
            in.seek(start);
            in.readFully(data);
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    TxtPosition position(Book b, int chapter, boolean network) throws IOException {
        String text=b.online==null?read(b,chapter):b.online.read(app,chapter,network);
        if(text==null) return null;
        return new TxtPosition(b.id,b.address(chapter),b.rich?"":chapters(b).get(chapter),text,b.rich,false);
    }

    JSONObject anchor(Book b, int chapter, int offset, boolean finished) throws IOException {
        if (!b.kindle || chapter < 0 || chapter >= b.count || offset < 0) return null;
        TxtPosition p = b.fixed(chapter) ? null : position(b, chapter, false);
        return anchorLoaded(b,chapter,offset,finished,p);
    }

    static JSONObject anchorLoaded(Book b,int chapter,int offset,boolean finished,TxtPosition p) throws IOException {
        if (b.online!=null && p==null) return null;
        int bytes = p == null || offset == 0 ? 0 : p.bytes(offset);
        if (bytes < 0) return null;
        try {
            JSONObject anchor = new JSONObject().put("chapter", b.address(chapter))
                    .put("document", p == null ? TxtPosition.hash(b.id.getBytes(StandardCharsets.UTF_8)) : p.document)
                    .put("offset", bytes).put("context", p == null ? "" : p.context(bytes));
            if (finished) anchor.put("finishedChapter", b.address(b.linearCount - 1));
            return anchor;
        } catch (JSONException invalid) {
            throw new IOException("阅读位置无效", invalid);
        }
    }

    int[] locate(Book b, JSONObject anchor) throws IOException { return locate(b,anchor,false); }

    int[] locate(Book b, JSONObject anchor, boolean network) throws IOException {
        int chapter=checkedChapter(b,anchor);
        if(chapter<0) return null;
        TxtPosition p = b.fixed(chapter) ? null : position(b, chapter, network);
        return locateLoaded(b,chapter,anchor,p);
    }

    static int checkedChapter(Book b, JSONObject anchor) throws IOException {
        if (!b.kindle || anchor == null) return -1;
        String document = anchor.optString("document");
        if (!document.matches("[0-9a-f]{16}")) return -1;
        int chapter=chapterIndex(b,b.id,anchor.optString("chapter"));
        if (chapter < 0) return -1;
        Object value = anchor.opt("offset");
        if (!(value instanceof Integer || value instanceof Long)) return -1;
        long bytes = ((Number)value).longValue();
        if (bytes < 0 || bytes > 2 * 1024 * 1024 || b.fixed(chapter) && bytes != 0) return -1;
        return chapter;
    }

    static int chapterIndex(Book b,String url,String path) throws IOException {
        if(b!=null && b.online!=null) return b.online.index(path);
        if(!path.startsWith(url+"/")) return -1;
        try {
            int n=Integer.parseInt(path.substring(url.length()+1));
            if(n<0 || n==Integer.MAX_VALUE || !path.equals(url+"/"+n)) return -1;
            return b==null?n:b.logical(n);
        } catch(NumberFormatException bad) { return -1; }
    }

    // The foreground reader already owns the exact text that will be drawn.
    static int[] locateLoaded(Book b,int chapter,JSONObject anchor,TxtPosition p) throws IOException {
        int bytes=anchor.optInt("offset",-1);
        if (bytes<0 || b.online!=null && p==null && bytes!=0) return null;
        int offset = p == null ? 0 : p.locate(anchor.optString("document"),bytes,anchor.optString("context"));
        if (offset < 0) return null;
        boolean finished = b.address(b.linearCount - 1).equals(anchor.optString("finishedChapter"));
        int percent = (int)(100 * (chapter + offset / (double)(p == null ? 1 : Math.max(1, p.body.length()))) / b.linearCount);
        return new int[]{chapter, offset, finished ? 100 : Math.max(1, Math.min(99, percent))};
    }

    void save(Book b, int chapter, int percent) {
        update(b, chapter, -1, percent, System.currentTimeMillis());
    }

    boolean resume(Book b, int chapter, int offset, int pct, long opened) {
        return update(b, offset < 0 ? -1 : chapter, offset, pct, opened);
    }

    private boolean update(Book b, int chapter, int offset, int pct, long opened) {
        if (b.cloud) return false;
        synchronized (shelf) {
            String existing = shelf.getString(b.id, null);
            if (existing == null) return false;
            try {
                JSONObject row = new JSONObject(existing);
                Book current = new Book(b.id, row, directory);
                if (current.kindle != b.kindle || current.count != b.count ||
                        b.online!=null && (current.online==null || !current.online.catalog.equals(b.online.catalog))) return false;
                if (chapter >= 0 && chapter < b.count) {
                    row.put("chapter", chapter).put("percent", Math.max(0, Math.min(100, pct)));
                    if (offset >= 0) home.edit().putInt("offset:" + b.id, offset).apply();
                }
                if (opened > 0) row.put("opened", opened).put("lastOpened", opened);
                shelf.edit().putString(b.id, row.toString()).apply();
                return true;
            } catch (JSONException invalid) {
                throw new IllegalStateException(invalid);
            }
        }
    }

    void keep(Book b) {
        if (!b.temporary) return;
        synchronized (shelf) {
            String existing = shelf.getString(b.id, null);
            if (existing == null) return;
            try {
                JSONObject row = new JSONObject(existing);
                if (!b.cacheId.equals(row.optString("cacheId"))) return;
                row.remove("cacheId");
                shelf.edit().putString(b.id, row.toString()).apply();
            } catch (JSONException ignored) { /* Do not rewrite an unreadable entry. */ }
        }
    }

    // The sync layer calls this at cold start only after acknowledging local edits.
    // Keep cloud metadata, home offsets and annotations outside this local cache.
    void expire(Book b) {
        if (b.temporary) discard(b, true);
    }

    // Unlike eviction, a confirmed deletion must not seed progress when
    // the same file is later imported again. Touch only app-owned paths.
    void purge(String url) throws IOException {
        synchronized(shelf) {
            if(Sync.active(url)) throw new Dav.Problem("请先关闭正在阅读的书籍");
            OfflineQueue.get(app).remove(url);
            for(String ext:new String[]{".publication",".online"}) {
                File dir=file(url,ext);
                if(dir.exists()) {
                    Publication.delete(dir);
                    if(dir.exists()) throw new IOException("无法清理图书副本");
                }
            }
            for(String ext:new String[]{".v2",".txt",""}) Files.deleteIfExists(file(url,ext).toPath());
            SharedPreferences.Editor update=home.edit();
            for(String prefix:new String[]{"offset:","saved-chapter:","saved-opened:","saved-percent:","embedded-cover:"})
                update.remove(prefix+url);
            if(url.equals(home.getString("last",""))) update.remove("last");
            if(!update.commit() || !shelf.edit().remove(url).commit()) throw new IOException("无法保存删除结果");
        }
        synchronized(Marks.class) {
            if(!Marks.store(app).edit().remove(url).commit()) throw new IOException("无法删除批注");
        }
    }

    void remove(Book b) {
        if (!b.cloud) discard(b, false);
    }

    private void discard(Book b, boolean expiring) {
        synchronized (shelf) {
            String existing = shelf.getString(b.id, null);
            if (existing == null) return;
            try {
                Book current = new Book(b.id, new JSONObject(existing), directory);
                if (expiring && (!current.temporary || !current.cacheId.equals(b.cacheId)
                        || current.lastOpened != b.lastOpened || current.chapter != b.chapter
                        || current.percent != b.percent)) return;
                b = current;
            } catch (JSONException ignored) {
                if (expiring) return;
            }
            if (b.kindle) {
                SharedPreferences.Editor saved = home.edit().putInt("saved-chapter:" + b.id, b.chapter)
                        .putLong("saved-opened:" + b.id, b.lastOpened)
                        .putInt("saved-percent:" + b.id, b.percent);
                if (expiring) {
                    if (!saved.commit()) return;
                } else saved.apply();
            }
            SharedPreferences.Editor removed = shelf.edit().remove(b.id);
            if (expiring) {
                // Cold-start cleanup runs in the background. Finish the metadata
                // writes before removing either file in case the process stops.
                if (!removed.commit()) return;
            } else removed.apply();
            if (b.online!=null) {
                OfflineQueue.get(app).remove(b.id);
                b.online.discard();
                return;
            }
            if (b.rich) { Publication.delete(publication(b)); return; }
            index(b).delete();
            file(b.id, ".txt").delete();
        }
    }
}
