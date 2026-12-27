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
        final String id, title, author, format;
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
        final int chapter, percent, count, linearCount;
        // "opened" also orders fresh local imports. Only lastOpened goes to WebDAV.
        final long opened, lastOpened;
        final boolean cloud, kindle, temporary;
        private final String cacheId;

        private Book(String id, JSONObject row) throws JSONException {
            this.id = id;
            title = row.getString("title");
            author = row.optString("author");
            count = row.getInt("count");
            if (count < 1 || count > TxtIndex.MAX_PARTS) throw new JSONException("无效目录");
            linearCount = row.optInt("linearCount", count);
            if (linearCount < 1 || linearCount > count) throw new JSONException("无效正文目录");
            chapter = Math.max(0, Math.min(count - 1, row.optInt("chapter")));
            percent = Math.max(0, Math.min(100, row.optInt("percent")));
            opened = row.optLong("opened");
            lastOpened = row.optLong("lastOpened", percent > 0 ? opened : 0);
            cloud = false;
            kindle = row.optInt("txtIndex") == 2 && id.startsWith("local://");
            format = row.optString("format", "txt");
            rich = !format.equals("txt");
            if (rich && (!kindle || !format.matches("epub|mobi|azw3"))) throw new JSONException("无效格式");
            JSONArray map = row.optJSONArray("spines");
            spines = map == null ? null : new int[count];
            if (map != null) for (int i = 0; i < count; i++) {
                int n = map.getInt(i);
                if (n < i || n >= 16384 || (i > 0 && n <= spines[i-1])) throw new JSONException("目录顺序异常");
                spines[i] = n;
            }
            JSONArray fixed = row.optJSONArray("fixed");
            if (fixed != null) for (int i = 0; i < fixed.length(); i++) {
                int page = fixed.getInt(i);
                if (page < 0 || page >= count) throw new JSONException("无效页码");
                fixedPages.set(page);
            }
            cacheId = row.optString("cacheId");
            temporary = kindle && !cacheId.isEmpty();
        }

        private Book(String id, String title, String author, long opened) {
            this.id = id;
            this.title = title;
            this.author = author;
            this.opened = opened;
            this.lastOpened = opened;
            linearCount = count = chapter = percent = 0;
            cloud = true;
            format = "";
            spines = null;
            rich = false;
            kindle = false;
            temporary = false;
            cacheId = "";
        }
    }

    static Book cloud(String id, String title, String author, long opened) {
        return new Book(id, title, author, opened);
    }

    private final ContentResolver resolver;
    private final SharedPreferences shelf, home;
    private final File directory;
    private final Publication publications;
    private File publication(Book b) { return file(b.id, ".publication"); }

    Books(Context c) {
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

    List<Book> list() {
        List<Book> result = new ArrayList<>();
        for (Map.Entry<String, ?> entry : shelf.getAll().entrySet()) {
            try {
                result.add(new Book(entry.getKey(), new JSONObject(entry.getValue().toString())));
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
        String name = Publication.meta(folder).optString("cover");
        if (!name.matches("[a-f0-9]{32}[.](jpg|png)")) return null;
        File image = new File(folder, "reader/cache/covers/" + name);
        return image.isFile() ? image : null;
    }

    File original(Book b) {
        if (!b.kindle) return null;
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
                     "application/vnd.amazon.ebook".equals(mime) ? ".azw3" : ".txt";
        return (name == null || name.isEmpty() ? "未命名书籍" : name) + ext;
    }

    Book add(Uri uri) throws IOException {
        try (InputStream raw = resolver.openInputStream(uri)) {
            if (raw == null) throw new IOException("无法打开文件");
            String name = filename(uri);
            String type = Publication.format(name);
            String title = name.substring(0, name.lastIndexOf('.')).trim();
            if (title.isEmpty()) title = "未命名书籍";
            return type.equals("txt") ? importFile(raw, null, title, "", false)
                    : importRich(raw, null, title, "", false, type);
        } catch (SecurityException denied) {
            throw new IOException("无法读取，请重新选择文件", denied);
        }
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
                Book old = existing == null ? null : new Book(id, row);
                if (old != null && !old.format.equals(type)) throw new IOException("原书格式不匹配");
                row.put("format", type).put("txtIndex", 2).put("count", items.length())
                        .put("linearCount", meta.optInt("linearChapterCount", items.length()))
                        .put("spines", merged ? map : null).put("fixed", fixed.length() == 0 ? null : fixed);
                if (temporary && (old == null || old.temporary)) row.put("cacheId", UUID.randomUUID().toString());
                else row.remove("cacheId");
                Book b = new Book(id, row);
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

    JSONObject page(Book b, int index) throws IOException {
        return page(b,index,800,1200,false);
    }

    JSONObject page(Book b, int index, int width, int height, boolean single) throws IOException {
        return publications.page(publication(b), b, index, width, height, single);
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
                Book previous = existing == null ? null : new Book(id, row);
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
                Book book = new Book(id, row);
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
        if (b.rich) return Publication.titles(publication(b), b);
        try (RandomAccessFile in = new RandomAccessFile(index(b), "r")) {
            in.seek(in.length() - 8);
            in.seek(in.readLong());
            List<String> result = new ArrayList<>(b.count);
            for (int i = 0; i < b.count; i++) result.add(in.readUTF());
            return result;
        }
    }

    String read(Book b, int chapter) throws IOException {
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

    private TxtPosition position(Book b, int chapter) throws IOException {
        return new TxtPosition(b.id, b.spine(chapter), b.rich ? "" : chapters(b).get(chapter), read(b, chapter), b.rich);
    }

    JSONObject anchor(Book b, int chapter, int offset, boolean finished) throws IOException {
        if (!b.kindle || chapter < 0 || chapter >= b.count || offset < 0) return null;
        TxtPosition p = b.fixed(chapter) ? null : position(b, chapter);
        int bytes = p == null || offset == 0 ? 0 : p.bytes(offset);
        if (bytes < 0) return null;
        try {
            JSONObject anchor = new JSONObject().put("chapter", b.id + "/" + b.spine(chapter))
                    .put("document", p == null ? TxtPosition.hash(b.id.getBytes(StandardCharsets.UTF_8)) : p.document)
                    .put("offset", bytes).put("context", p == null ? "" : p.context(bytes));
            if (finished) anchor.put("finishedChapter", b.id + "/" + b.spine(b.linearCount - 1));
            return anchor;
        } catch (JSONException invalid) {
            throw new IOException("阅读位置无效", invalid);
        }
    }

    int[] locate(Book b, JSONObject anchor) throws IOException {
        if (!b.kindle || anchor == null) return null;
        String path = anchor.optString("chapter");
        String document = anchor.optString("document");
        if (!path.startsWith(b.id + "/") || !document.matches("[0-9a-f]{16}")) return null;
        int chapter;
        try {
            chapter = Integer.parseInt(path.substring(b.id.length() + 1));
        } catch (NumberFormatException invalid) { return null; }
        if (!path.equals(b.id + "/" + chapter)) return null;
        chapter = b.logical(chapter);
        if (chapter < 0) return null;
        Object value = anchor.opt("offset");
        if (!(value instanceof Integer || value instanceof Long)) return null;
        long bytes = ((Number)value).longValue();
        if (bytes < 0 || bytes > 2 * 1024 * 1024) return null;
        if (b.fixed(chapter) && bytes != 0) return null;
        TxtPosition p = b.fixed(chapter) ? null : position(b, chapter);
        int offset = p == null ? 0 : p.locate(document, (int)bytes, anchor.optString("context"));
        if (offset < 0) return null;
        boolean finished = (b.id + "/" + b.spine(b.linearCount - 1)).equals(anchor.optString("finishedChapter"));
        int percent = (int)(100 * (chapter + offset / (double)(p == null ? 1 : Math.max(1, p.body.length()))) / b.linearCount);
        return new int[]{chapter, offset, finished ? 100 : Math.max(1, Math.min(99, percent))};
    }

    void save(Book b, int chapter, int percent) {
        update(b, chapter, -1, percent, System.currentTimeMillis());
    }

    void resume(Book b, int chapter, int offset, int pct, long opened) {
        update(b, offset < 0 ? -1 : chapter, offset, pct, opened);
    }

    private void update(Book b, int chapter, int offset, int pct, long opened) {
        if (b.cloud) return;
        synchronized (shelf) {
            String existing = shelf.getString(b.id, null);
            if (existing == null) return;
            try {
                JSONObject row = new JSONObject(existing);
                Book current = new Book(b.id, row);
                if (current.kindle != b.kindle || current.count != b.count) return;
                if (chapter >= 0 && chapter < b.count) {
                    row.put("chapter", chapter).put("percent", Math.max(0, Math.min(100, pct)));
                    if (offset >= 0) home.edit().putInt("offset:" + b.id, offset).apply();
                }
                if (opened > 0) row.put("opened", opened).put("lastOpened", opened);
                shelf.edit().putString(b.id, row.toString()).apply();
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

    void remove(Book b) {
        if (!b.cloud) discard(b, false);
    }

    private void discard(Book b, boolean expiring) {
        synchronized (shelf) {
            String existing = shelf.getString(b.id, null);
            if (existing == null) return;
            try {
                Book current = new Book(b.id, new JSONObject(existing));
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
            if (b.rich) { Publication.delete(publication(b)); return; }
            index(b).delete();
            file(b.id, ".txt").delete();
        }
    }
}
