// SPDX-License-Identifier: AGPL-3.0-only
// Modified for Legado plus, 2026-12-28. See NOTICE.md for attribution.
// The original Android TXT importer drew on TxtReader.java by jun3chou and
// LegadoBox contributors (https://github.com/jun3chou/LegadoBox, AGPL-3.0,
// 1329457408f465cf47e902b865597560237d4f5d). Synced titles, boundaries and
// encoding decisions now follow the Kindle worker.
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_16BE;
import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Matches Kindle engine/txt_import.rs and local_books.rs, irrespective of screen layout.
 * File layout stays compatible with books-v1: UTF-8 sections, writeUTF titles, count+1 offsets. */
final class TxtIndex extends OutputStream {
    static final int MAX_BYTES = 96 * 1024, MAX_PARTS = 16384, MAX_FILE = 256 * 1024 * 1024;
    private static final Pattern HEADING = Pattern.compile(
            "(?:序|序言|楔子|前言|后记|後記)$|第[\\p{Z}\\t]*[0-9０-９〇○零一二两兩三四五六七八九十百千万萬亿億壹贰貳叁參肆伍陆陸柒捌玖拾佰仟]+[\\p{Z}\\t]*[章节節回卷集部篇话話]");
    private final List<Long> starts = new ArrayList<>(), normalized = new ArrayList<>();
    final List<String> titles = new ArrayList<>();
    private final DataOutputStream out;
    private final String id;
    private final byte[] pending = new byte[3 * MAX_BYTES];
    private int used, section, tocBytes = 1;
    private long outputBytes, inputBytes;
    private boolean midLine;
    private String title;

    private TxtIndex(DataOutputStream out, String id) {
        this.out = out;
        this.id = id;
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static String hex(byte[] digest) {
        return String.format(Locale.ROOT, "%064x", new BigInteger(1, digest));
    }

    // Neither SAF nor WebDAV streams need to be seekable. Keep the exact bytes
    // (including encoding, BOM and original line endings) for subsequent uploads.
    static final class Source {
        final String id;
        final Charset charset;
        final int bom;

        Source(InputStream raw, File original, String expected) throws IOException {
            MessageDigest digest = sha256();
            byte[] buf = new byte[65536], prefix = new byte[3];
            int count = 0, little = 0, big = 0, first = 0;
            try (FileOutputStream file = new FileOutputStream(original)) {
                for (int n; (n = raw.read(buf)) != -1;) {
                    checkCancelled();
                    if (count + n > MAX_FILE) throw new IOException("TXT 文件超过 256 MiB");
                    if (count < 3) System.arraycopy(buf, 0, prefix, count, Math.min(n, 3 - count));
                    for (int i = 0; i < n; i++) {
                        if (((count + i) & 1) == 0) first = buf[i];
                        else if (buf[i] == 0 && (first == '\n' || first == '\r')) little++;
                        else if (first == 0 && (buf[i] == '\n' || buf[i] == '\r')) big++;
                    }
                    count += n;
                    digest.update(buf, 0, n);
                    file.write(buf, 0, n);
                }
                file.getFD().sync();
            }
            id = "local://" + hex(digest.digest());
            if (expected != null && !id.equals(expected)) throw new IOException("云端 TXT 原文件校验失败");
            int mark = (prefix[0] & 255) << 8 | (prefix[1] & 255);
            if (mark == 0xfffe) { charset = UTF_16LE; bom = 2; }
            else if (mark == 0xfeff) { charset = UTF_16BE; bom = 2; }
            else if (mark == 0xefbb && (prefix[2] & 255) == 0xbf) { charset = UTF_8; bom = 3; }
            else {
                bom = 0;
                charset = count % 2 != 0 ? null : little >= 2 && big == 0 ? UTF_16LE
                        : big >= 2 && little == 0 ? UTF_16BE : null;
            }
        }

        TxtIndex build(File source, File target) throws IOException {
            try {
                return decode(source, target, charset == null ? UTF_8 : charset);
            } catch (CharacterCodingException invalid) {
                if (charset != null) throw new IOException("TXT 编码错误", invalid);
                try {
                    return decode(source, target, Charset.forName("GB18030"));
                } catch (CharacterCodingException unknown) {
                    throw new IOException("无法识别 TXT 编码", unknown);
                }
            }
        }

        private TxtIndex decode(File source, File target, Charset encoding) throws IOException {
            try (FileInputStream input = new FileInputStream(source)) {
                input.getChannel().position(bom);
                try (Reader reader = new InputStreamReader(input, encoding.newDecoder())) {
                    return index(reader, target, id);
                }
            }
        }
    }

    static TxtIndex index(Reader input, File target, String id) throws IOException {
        try (FileOutputStream file = new FileOutputStream(target);
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(file))) {
            TxtIndex index = new TxtIndex(out, id);
            try (Writer utf8 = new OutputStreamWriter(index, UTF_8)) {
                char[] buf = new char[16384];
                boolean cr = false;
                for (int n; (n = input.read(buf)) != -1;) {
                    checkCancelled();
                    int len = 0;
                    for (int i = 0; i < n; i++) {
                        char c = buf[i];
                        boolean skip = cr && c == '\n';
                        cr = c == '\r';
                        if (skip) continue;
                        if (cr || c == '\f') c = '\n';
                        if (Character.isISOControl(c) && c != '\n' && c != '\t')
                            throw new IOException("TXT 含有无效控制字符");
                        buf[len++] = c;
                    }
                    utf8.write(buf, 0, len);
                }
            }
            index.consume(true);
            if (index.titles.isEmpty()) throw new IOException("TXT 中没有正文");
            for (String title : index.titles) out.writeUTF(title);
            for (long start : index.starts) out.writeLong(start);
            out.writeLong(index.outputBytes);
            out.flush();
            file.getFD().sync();
            return index;
        }
    }

    private static void checkCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("导入已取消");
    }

    @Override public void write(int b) throws IOException {
        if (used == pending.length) consume(false);
        pending[used++] = (byte)b;
    }

    @Override public void write(byte[] data, int off, int size) throws IOException {
        while (size > 0) {
            if (used == pending.length) consume(false);
            int copy = Math.min(pending.length - used, size);
            System.arraycopy(data, off, pending, used, copy);
            used += copy;
            off += copy;
            size -= copy;
        }
    }

    static String trim(String s) {
        int begin = 0, end = s.length();
        while (begin < end && space(s.charAt(begin))) begin++;
        while (end > begin && space(s.charAt(end - 1))) end--;
        return s.substring(begin, end);
    }

    private static boolean space(char c) { return c == '\n' || c == '\t' || Character.isSpaceChar(c); }

    private String heading(int from, int end) {
        String line = trim(new String(pending, from, end - from, UTF_8));
        return line.length() <= 180 && HEADING.matcher(line).lookingAt()
                && line.getBytes(UTF_8).length <= 180 ? line : null;
    }

    // Read ahead by a full section before deciding where the previous one ends.
    private void consume(boolean last) throws IOException {
        int start = 0;
        while (start < used && (last || used - start > 2 * MAX_BYTES)) {
            checkCancelled();
            int end = start;
            while (end < used && end - start < MAX_BYTES) {
                int next = end;
                while (next < used && pending[next++] != '\n') {}
                if (end != start || !midLine) {
                    String found = heading(end, next);
                    if (found != null) {
                        if (end != start) break;
                        title = found;
                        section = 0;
                    }
                }
                end = next;
            }
            if (end - start > MAX_BYTES) {
                end = start + MAX_BYTES;
                while ((pending[end] & 0xc0) == 0x80) end--;
                for (int i = end - 1; i >= start + MAX_BYTES / 2; i--) {
                    if (pending[i] == '\n') { end = i + 1; break; }
                }
            }
            int size = end - start;
            if (!trim(new String(pending, start, size, UTF_8)).isEmpty()) {
                String name = title == null ? "正文 " + (titles.size() + 1)
                        : section == 0 ? title : title + "（续 " + section + "）";
                add(name, start, size);
                section++;
            }
            midLine = pending[end - 1] != '\n';
            inputBytes += size;
            start = end;
        }
        used -= start;
        System.arraycopy(pending, start, pending, 0, used);
    }

    private void add(String name, int start, int size) throws IOException {
        if (titles.size() >= MAX_PARTS) throw new IOException("TXT 分段超过 16384 节，请分卷后导入");
        // Count serde_json's escaped UTF-8 catalog bytes, including the worker envelope.
        String escaped = name.replace("\\", "\\\\").replace("\"", "\\\"").replace("\t", "\\t");
        String item = "{\"name\":\"" + escaped + "\",\"url\":\"" + id + "/" + titles.size()
                + "\",\"readingBytes\":" + size + "}";
        tocBytes += 1 + item.getBytes(UTF_8).length;
        if (tocBytes > 4 * 1024 * 1024 - "{\"ok\":true,\"result\":}".length())
            throw new IOException("TXT 目录过长，请分卷后导入");
        titles.add(name);
        starts.add(outputBytes);
        normalized.add(inputBytes);
        out.write(pending, start, size);
        outputBytes += size;
    }

    // The previous app used different sections, but its concatenated normalized
    // text still supplied an absolute byte position. Map it before replacing the index.
    int[] relocate(long absolute) {
        int at = 0;
        while (at + 1 < normalized.size() && normalized.get(at + 1) <= absolute) at++;
        long size = (at + 1 < starts.size() ? starts.get(at + 1) : outputBytes) - starts.get(at);
        long offset = Math.max(0, absolute - normalized.get(at));
        if (offset >= size && at + 1 < starts.size()) return new int[]{at + 1, 0};
        return new int[]{at, (int)Math.min(offset, size)};
    }
}
