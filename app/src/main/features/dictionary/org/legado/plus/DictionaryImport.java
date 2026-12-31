// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONException;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One picker selection, one private staging directory. The caller owns installation and cleanup. */
final class DictionaryImport {
    interface Opener { InputStream open() throws IOException; }
    record Input(String name, Opener source) {}
    record Result(String name, int count, int skipped) {}

    static final int MAX_FILE = 512 * 1024 * 1024;
    private static final int MAX_ENTRIES = 500_000;
    private static final String MISSING = "请选择同名的 .ifo、.idx 或 .idx.gz、.dict 或 .dict.dz，有 .syn 时请一并选择";
    private static final String INVALID = "词典格式不正确或文件不完整，请检查后重试";
    private static final String UNREADABLE = "无法读取词典，请重新选择文件";
    private static final Pattern TYPE = Pattern.compile(
            "(.+?)\\.(tsv|tab|txt|u8|ifo|idx(?:\\.gz)?|dict(?:\\.dz)?|syn)", Pattern.CASE_INSENSITIVE);

    private final Map<String,Input> files = new LinkedHashMap<>();
    private final String main;
    private final File compiled;
    private final String cloudName,cloudHash;

    // Only ResourceSync feeds this route, after checking length and digest.
    // The isolated parser must also verify every lookup record before publication.
    DictionaryImport(File compiled,String cloudName,String cloudHash) {
        this.compiled=compiled;
        this.cloudName=cloudName;
        this.cloudHash=cloudHash;
        main="kld";
    }

    static List<Input> select(Context context, List<Uri> files) throws IOException {
        checkSize(files);
        ContentResolver resolver = context.getContentResolver();
        List<Input> inputs = new ArrayList<>(files.size());
        for (Uri uri : files) {
            checkCancelled();
            if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) ||
                    uri.getAuthority() == null || uri.getAuthority().isEmpty()) throw new IOException(UNREADABLE);
            // Ask for a display name only. The provider may report no size or
            // return a pipe; the actual byte limit is enforced as we read.
            String name = null;
            try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (column >= 0 && !cursor.isNull(column)) name = cursor.getString(column);
                }
            } catch (RuntimeException denied) { throw new IOException(UNREADABLE); }
            if (name == null || name.isEmpty()) name = uri.getLastPathSegment();
            inputs.add(new Input(name, () -> resolver.openInputStream(uri)));
        }
        return inputs;
    }

    private static void checkSize(List<?> files) throws IOException {
        if (files == null || files.isEmpty()) throw new IOException("请先选择词典文件");
        if (files.size() > 4) throw new IOException("每次只能导入一部词典，最多选择 4 个文件");
    }

    DictionaryImport(List<Input> inputs) throws IOException {
        compiled=null;
        cloudName=cloudHash=null;
        checkSize(inputs);
        String base = null, text = null;
        for (Input input : inputs) {
            if (input == null || input.source() == null) throw new IOException(UNREADABLE);
            String name = input.name();
            if (name == null || name.length() > 255 || name.getBytes(UTF_8).length > 255 ||
                    name.startsWith(".") || name.contains("/") || name.contains("\\") ||
                    name.codePoints().anyMatch(cp -> Character.isISOControl(cp) ||
                            Character.getType(cp) == Character.FORMAT))
                throw new IOException("词典文件名无效，请重命名后重新选择");
            Matcher match = TYPE.matcher(name);
            if (!match.matches() || match.group(1).trim().isEmpty())
                throw new IOException("支持 UTF-8 词典（.tsv、.tab、.txt、.u8）和 StarDict 词典");
            String ext = match.group(2).toLowerCase(Locale.ROOT);
            if (base != null && !base.equals(match.group(1)))
                throw new IOException("请只选择一部词典，StarDict 配套文件必须同名");
            base = match.group(1);
            if (files.put(ext, input) != null) throw new IOException("请勿重复选择同一个词典文件");
            if (ext.matches("tsv|tab|txt|u8")) text = ext;
        }
        if (text != null) {
            if (files.size() != 1) throw new IOException("文本词典只需选择一个文件");
            main = text;
        } else {
            if (files.containsKey("idx") && files.containsKey("idx.gz") ||
                    files.containsKey("dict") && files.containsKey("dict.dz"))
                throw new IOException("压缩和未压缩的配套文件只需选择一种");
            if (!files.containsKey("ifo") || !(files.containsKey("idx") || files.containsKey("idx.gz")) ||
                    !(files.containsKey("dict") || files.containsKey("dict.dz"))) throw new IOException(MISSING);
            main = "ifo";
        }
    }

    String filename() { return compiled==null?files.get(main).name():cloudHash+".kld"; }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("词典导入已取消");
    }

    private static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    private static void copy(File dir, String ext, Input item, byte[] buffer) throws IOException {
        checkCancelled();
        int limit = ext.equals("ifo") ? 65536 : MAX_FILE;
        int remaining = limit;
        // Only normalized, allowlisted suffixes reach the filesystem or argv.
        File file = new File(dir, "source." + ext);
        try (InputStream in = item.source().open();
             OutputStream out = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE_NEW)) {
            if (in == null) throw new Problem(UNREADABLE);
            while (true) {
                checkCancelled();
                int n = in.read(buffer, 0, Math.min(buffer.length, remaining + 1));
                if (n < 0) break;
                if (n == 0) throw new Problem(UNREADABLE);
                if (n > remaining) throw new Problem(ext.equals("ifo") ?
                        "StarDict 的 .ifo 文件不能超过 64 KiB" : "单个词典文件不能超过 512 MiB");
                out.write(buffer, 0, n);
                remaining -= n;
            }
            // A zero-length .syn is valid when the header declares no aliases.
            // The parser checks the exact alias count for non-empty tables.
            if (remaining == limit && !ext.equals("syn")) throw new Problem("所选词典文件为空");
        } catch (Problem e) { throw e; }
        catch (InterruptedIOException e) { throw new InterruptedIOException("词典导入已取消"); }
        catch (IOException | RuntimeException denied) {
            checkCancelled();
            throw new IOException("词典复制失败，请检查文件读取权限和可用空间");
        }
    }

    Result run(Context context, File dir) throws IOException {
        checkCancelled();
        if (dir == null || !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("词典临时目录不可用");
        String[] contents = dir.list();
        if (contents == null || contents.length != 0) throw new IOException("请使用空的词典临时目录");
        if(compiled!=null) Files.move(compiled.toPath(),new File(dir,"source.kld").toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        byte[] buffer = new byte[65536];
        for (Map.Entry<String,Input> entry : files.entrySet()) copy(dir, entry.getKey(), entry.getValue(), buffer);
        checkCancelled();
        ProcessBuilder builder = new Publication(context).command(dir, "dictionary", "source." + main);
        Process process;
        try {
            File sink = new File("/dev/null");
            process = builder.redirectInput(sink).redirectOutput(sink).start();
        } catch (IOException | SecurityException unavailable) {
            throw new IOException("无法启动词典解析组件");
        }
        try {
            if (!process.waitFor(300, TimeUnit.SECONDS)) throw new IOException("词典解析超时，请检查文件后重试");
            switch (process.exitValue()) {
                case 0 -> { }
                case 2 -> throw new IOException(MISSING);
                case 3 -> throw new IOException("词典超出上限，最多 50 万条，数据不超过 512 MiB，文本每行不超过 256 KiB");
                default -> throw new IOException(INVALID);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("词典导入已取消");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        checkCancelled();
        Result result = verify(dir);
        checkCancelled();
        return result;
    }

    private Result verify(File dir) throws IOException {
        File meta = new File(dir, "dictionary.json"), data = new File(dir, "dictionary.kld");
        try {
            if (!Files.isRegularFile(meta.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    !Files.isRegularFile(data.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    meta.length() < 2 || meta.length() > 4096) throw new IOException();
            JSONObject info = new JSONObject(new String(Files.readAllBytes(meta.toPath()), UTF_8));
            String title = info.getString("name").trim();
            int count = info.getInt("count"), skipped = info.getInt("skipped");
            if (count < 1 || count > MAX_ENTRIES || skipped < 0) throw new IOException();
            // The worker already verified each tuple. Recheck the header and
            // expected file length without rescanning up to half a gigabyte.
            try (RandomAccessFile input = new RandomAccessFile(data, "r")) {
                if (input.readInt() != 0x4b4c4431) throw new IOException();
                int end = Integer.reverseBytes(input.readInt());
                if (Integer.reverseBytes(input.readInt()) != count ||
                        end < 12 + 3 * count || end > MAX_FILE || input.length() != end + 16L * count)
                    throw new IOException();
            }
            if (title.isEmpty() || title.codePoints().anyMatch(cp -> Character.getType(cp) == Character.FORMAT))
                title = filename().substring(0, filename().lastIndexOf('.')).trim();
            return new Result(compiled==null?title:cloudName, count, skipped);
        } catch (IOException | JSONException invalid) {
            throw new IOException("词典索引校验失败，请重新导入");
        }
    }
}
