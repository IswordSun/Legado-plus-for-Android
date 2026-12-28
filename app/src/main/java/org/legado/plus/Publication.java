// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Original, Kindle index and derived chapter data occupy one private directory.
 * The advertised file hash is always computed before opening the container. */
final class Publication {
    static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    private final File worker;
    private static final int MIB = 1024 * 1024;
    private static final Object CACHE = new Object();

    Publication(Context c) {
        worker = new File(c.getApplicationInfo().nativeLibraryDir, "libplusreader.so");
    }

    static String format(String name) throws IOException {
        String type = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!type.matches("txt|epub|mobi|azw3")) throw new Problem("支持 TXT、EPUB、MOBI 和 AZW3");
        return type;
    }

    static File original(File dir, String type) {
        File raw = new File(dir, "original." + type);
        return type.equals("epub") && !raw.isFile() ? new File(dir, "book.epub") : raw;
    }

    static void delete(File dir) {
        if (!Files.isSymbolicLink(dir.toPath()) && dir.isDirectory()) {
            File[] entries = dir.listFiles();
            if (entries != null) for (File item : entries) delete(item);
        }
        dir.delete();
    }

    static String copy(File dir, InputStream raw, String type) throws IOException {
        MessageDigest hash = TxtIndex.sha256();
        try (OutputStream out = new FileOutputStream(original(dir, type))) {
            byte[] buffer = new byte[65536];
            // engine/local_books.rs Format::limit. Apply while streaming, before conversion.
            long limit = type.equals("epub") ? 0xffffffffL : 512L * MIB;
            long total = 0;
            for (int n; (n = raw.read(buffer)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("导入已取消");
                total += n;
                if (total > limit) throw new Problem(type.equals("epub")
                        ? "EPUB 文件需小于 4 GiB" : "MOBI 和 AZW3 文件不能超过 512 MiB");
                hash.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            if (total == 0) throw new Problem("文件为空");
        }
        return "local://" + TxtIndex.hex(hash.digest());
    }

    private ProcessBuilder command(File dir, String op, String... args) throws IOException {
        if (!worker.canExecute()) throw new Problem("此设备缺少匹配的阅读组件");
        List<String> cmd = new ArrayList<>();
        cmd.add(worker.getAbsolutePath());
        cmd.add(op);
        cmd.add(dir.getAbsolutePath());
        java.util.Collections.addAll(cmd, args);
        // No shell, external storage, WebView or network. Never pass account data to a parser.
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir);
        pb.environment().clear();
        pb.environment().put("TMPDIR", dir.getAbsolutePath());
        return pb.redirectError(new File("/dev/null"));
    }

    private void run(File dir, String op, String... args) throws IOException {
        Process process = command(dir,op,args).redirectOutput(new File("/dev/null")).start();
        try {
            if (!process.waitFor(op.equals("page") ? 45 : 300, TimeUnit.SECONDS))
                throw new Problem("解析超时，请检查书籍文件");
            if (process.exitValue() != 0)
                throw new Problem(op.equals("page") ? "无法解析此章节" : "无法导入，请检查文件是否完整或受保护");
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("已取消解析");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    // One independent, read-only archive per search. The UI's CACHE lock is
    // never acquired, even when the foreground reader opens the same spine.
    Books.SearchSession openSearch(File dir, Books.Book book) throws IOException {
        if (!book.rich) throw new Problem("不支持此书籍格式");
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("查找已取消");
        return new Search(book, command(dir,"search").start());
    }

    private static final class Search implements Books.SearchSession {
        private final Books.Book book;
        private final Process child;
        private final DataInputStream input;
        private final DataOutputStream output;
        // A pipe read does not respond to interruption. Keep the caller free
        // to kill a stuck child without spinning or polling between chapters.
        private final ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r,"book-search-pipe"));

        Search(Books.Book book, Process child) {
            this.book = book;
            this.child = child;
            input = new DataInputStream(child.getInputStream());
            output = new DataOutputStream(child.getOutputStream());
        }

        private byte[] exchange(int spine) throws IOException {
            output.writeInt(spine);
            output.flush();
            int size = input.readInt();
            if (size < 0 || size > 8 * MIB) throw new Problem("无效的查找结果");
            byte[] data = new byte[size];
            input.readFully(data);
            return data;
        }

        @Override public JSONObject page(int index) throws IOException {
            if (index < 0 || index >= book.count || book.fixed(index)) throw new Problem("无效的查找章节");
            try {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                Future<byte[]> transfer = io.submit(() -> exchange(book.spine(index)));
                byte[] data = transfer.get(30, TimeUnit.SECONDS);
                // A zero frame means only this chapter failed. The next
                // request can still use the same archive and reading index.
                if (data.length == 0) throw new Problem("无法解析此章节");
                JSONObject result = new JSONObject(new String(data, UTF_8));
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!(result.opt("text") instanceof String) || result.optJSONArray("images") == null ||
                        result.optJSONArray("hidden") == null || result.optJSONArray("notes") == null)
                    throw new Problem("查找结果不完整");
                return result;
            } catch (InterruptedException cancelled) {
                close();
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("查找已取消");
            } catch (TimeoutException slow) {
                close();
                throw new Problem("解析章节超时");
            } catch (ExecutionException | RejectedExecutionException stopped) {
                close();
                throw new Problem("无法继续解析书籍");
            } catch (JSONException malformed) {
                throw new Problem("查找结果无效");
            }
        }

        @Override public boolean closed() {return io.isShutdown();}

        @Override public void close() {
            io.shutdownNow();
            if (child.isAlive()) child.destroyForcibly();
            try { output.close(); } catch (IOException ignored) {}
            try { input.close(); } catch (IOException ignored) {}
        }
    }

    private static JSONObject json(File file, int limit) throws IOException {
        if (file.length() < 2 || file.length() > limit) throw new Problem("书籍索引损坏");
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), UTF_8));
        } catch (JSONException e) { throw new IOException("书籍索引无效", e); }
    }

    static JSONObject meta(File dir) throws IOException {
        return json(new File(dir, "meta.json"), 4 * MIB);
    }

    void inspect(File dir, String type, String id, String title) throws IOException {
        run(dir, "import", type, id, title);
    }

    static List<String> titles(File dir, Books.Book b) throws IOException {
        try {
            JSONArray items = meta(dir).getJSONArray("chapters");
            if (items.length() != b.count) throw new Problem("目录损坏");
            List<String> titles = new ArrayList<>(b.count);
            for (int i = 0; i < b.count; i++) titles.add(items.getJSONObject(i).getString("name"));
            return titles;
        } catch (JSONException bad) { throw new IOException("无效的章节索引", bad); }
    }

    static JSONArray navigation(File dir, Books.Book b) throws IOException {
        try {
            JSONArray items = meta(dir).getJSONArray("navigation");
            for (int i = 0; i < items.length(); i++) {
                JSONObject row = items.getJSONObject(i);
                int index = row.optInt("chapter", -1);
                row.put("spine", b.spine(index)).put("title", row.getString("name"));
            }
            return items;
        } catch (JSONException bad) { throw new IOException("无效的目录", bad); }
    }

    JSONObject page(File dir, Books.Book b, int index, int width, int height, boolean single) throws IOException {
        if (!b.rich || index < 0 || index >= b.count) throw new Problem("无效的章节");
        if (width <= 0 || height <= 0) throw new Problem("无效的页面尺寸");
        // Respect the shared decoder limits even with a foldable / external display.
        double scale = Math.min(1, Math.min(4096.0 / Math.max(width, height),
                Math.sqrt(1986.0 * 2648 / width / height)));
        boolean fixed = b.fixed(index);
        File file = new File(dir, fixed ? "viewport.json" : "flow3-" + index + ".json");
        JSONObject value;
        synchronized (CACHE) {
            if (fixed || !file.isFile()) run(dir, "page", Integer.toString(index),
                    Integer.toString(Math.max(1,(int)(width*scale))),
                    Integer.toString(Math.max(1,(int)(height*scale))), Boolean.toString(single));
            // viewport.json is a per-book reply, read it before a second request can run.
            value = json(file, 8 * MIB);
        }
        if (!(value.opt("text") instanceof String)) throw new Problem("章节内容无效");
        JSONArray images = value.optJSONArray("images");
        if (images != null) {
            File root = new File(dir.getCanonicalFile(), "images");
            for (int i = images.length() - 1; i >= 0; i--) {
                JSONObject image = images.optJSONObject(i);
                File path = new File(image == null ? "" : image.optString("file"));
                if (!path.isAbsolute() || !root.equals(path.getCanonicalFile().getParentFile())
                        || !Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS)) images.remove(i);
            }
        }
        try {
            if (fixed) {
                if (!value.optBoolean("fixed") || images == null || images.length() != 1)
                    throw new Problem("固定页面缺失");
                for (String slot : new String[]{"first","last","left","right"})
                    value.put(slot,b.logical(value.optInt(slot,-1)));
                if (value.getInt("first") < 0 || value.getInt("first") > index || value.getInt("last") < index)
                    throw new Problem("跨页范围无效");
            } else if (value.has("fonts")) {
                value.put("fontRoot",new File(dir,"fonts").getAbsolutePath());
            }
        } catch (JSONException bad) { throw new IOException(bad); }
        return value;
    }
}
