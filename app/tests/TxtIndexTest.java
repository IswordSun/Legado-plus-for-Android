// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;

/** Host test. Run with app/tests/txt_worker.py and a local Kindle host worker. */
public final class TxtIndexTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static String encode(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(UTF_8));
    }

    private static void positions() {
        String text = "第一章 纸船\n海🛶𠀀 海岸边有一张纸船。申时，它从画里驶向远方。\n";
        TxtPosition p = new TxtPosition("local://example", 0, "第一章 纸船", text);
        check(p.document.equals("414282f9fa9275f3"));
        check(p.body.startsWith("海🛶𠀀"));
        check(p.bytes(0) == 17 && p.offset(0) == 0 && p.offset(3) == 0);
        check(p.bytes(1) == 20 && p.bytes(2) == -1 && p.bytes(3) == 24);
        check(p.offset(21) == -1 && p.offset(24) == 3);
        check(p.bytes(-1) == -1 && p.offset(1000) == -1);
        check(p.context(0).isEmpty() && p.context(24).startsWith("𠀀"));
        check(p.context(p.bytes(p.body.length() - 2)).isEmpty());
        String extra = "🛶".repeat(20);
        TxtPosition q = new TxtPosition("local://example", 0, "第一章 纸船", "第一章 纸船\n" + extra + p.body);
        check(q.locate(p.document, 24, p.context(24)) == extra.length() + 3);
        check(q.before(q.bytes(extra.length())).equals("🛶".repeat(12)));
        check(q.after(q.bytes(0)).equals("🛶".repeat(12)));
        check(q.context(q.bytes(0)).getBytes(UTF_8).length <= 96);
        check(new TxtPosition("x", 0, "x", text + text).locate(p.document, 24, p.context(24)) == -1);
    }

    private static void legacy(File target) throws Exception {
        String old = "Chapter 1\n海🛶𠀀\n第一○○回 纸船\n有一首歌。\n";
        TxtIndex migrated = TxtIndex.index(new StringReader(old), target, "legacy");
        int at = old.substring(0, old.indexOf("首")).getBytes(UTF_8).length;
        int[] to = migrated.relocate(at);
        check(to[0] == 1);
        TxtPosition p = new TxtPosition("legacy", 1, migrated.titles.get(1), old.substring(old.indexOf("第一")));
        check(p.offset(to[1]) == 2 && p.body.charAt(p.offset(to[1])) == '首');
        for (String bad : new String[]{" \n　", "a\u0000b", "a\u007fb", "a\u009fb"}) {
            try {
                TxtIndex.index(new StringReader(bad), target, "invalid");
                throw new AssertionError("accepted invalid text");
            } catch (IOException expected) { /* Matches Kindle. */ }
        }
    }

    public static void main(String[] args) throws Exception {
        positions();
        File input = new File(args[0]), copy = new File(args[1]), target = new File(args[2]);
        legacy(target);
        byte[] bytes = Files.readAllBytes(input.toPath());
        try {
            new TxtIndex.Source(new ByteArrayInputStream(bytes), copy, "local://" + "0".repeat(64));
            throw new AssertionError("bad hash accepted");
        } catch (IOException expected) {
            check(expected.getMessage().contains("校验"));
        }
        // Simulate short, odd-sized reads and split signatures on a WebDAV response.
        TxtIndex.Source source = new TxtIndex.Source(new ByteArrayInputStream(bytes) {
            @Override public int read(byte[] dst, int start, int size) {
                return super.read(dst, start, Math.min(pos < 4 ? 1 : 677, size));
            }
        }, copy, args[3]);
        check(Arrays.equals(bytes, Files.readAllBytes(copy.toPath())));
        TxtIndex index = source.build(copy, target);
        int count = index.titles.size();
        try (RandomAccessFile in = new RandomAccessFile(target, "r")) {
            in.seek(in.length() - 8);
            in.seek(in.readLong());
            for (int i = 0; i < count; i++) check(index.titles.get(i).equals(in.readUTF()));
            check(in.getFilePointer() == in.length() - (count + 1) * 8L);
            for (int i = 0; i < count; i++) {
                in.seek(in.length() - (count + 1 - i) * 8L);
                long first = in.readLong(), last = in.readLong();
                byte[] data = new byte[(int)(last - first)];
                in.seek(first);
                in.readFully(data);
                String title = index.titles.get(i);
                TxtPosition p = new TxtPosition(source.id, i, title, new String(data, UTF_8));
                int n = p.bytes(0);
                for (int a = 0; a < p.body.length();) {
                    int cp = p.body.codePointAt(a);
                    check(p.bytes(a) == n && p.offset(n) == a);
                    n += cp < 128 ? 1 : cp < 2048 ? 2 : cp < 65536 ? 3 : 4;
                    a += Character.charCount(cp);
                }
                check(n == data.length);
                System.out.println(p.chapter + "\t" + encode(title) + "\t" + encode(p.raw) + "\t" + p.document);
            }
        }
    }
}
