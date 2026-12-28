// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Runs without Android, a device or a paired account. */
public final class BoxNotesTest {
    public static void main(String[] args) throws Exception {
        var a = new BoxNotes.Book("private-1", "海/岛", "甲");
        var b = new BoxNotes.Book("private-2", "海/岛", "乙");
        var rows = new ArrayList<BoxNotes.Item>();
        rows.add(new BoxNotes.Item(a, "第一章", "划线", "云[帆]\r\n# 归航", ""));
        var single = new BoxNotes.Export(rows, true);
        rows.add(new BoxNotes.Item(b, "", "笔记", "海风", "1. <潮汐>"));
        var all = new BoxNotes.Export(rows, false);
        rows.clear();
        check(single.filename().equals("海_岛-阅读笔记.md"));
        check(all.filename().equals("Kindle-阅读笔记.txt"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        single.write(out);
        check(out.toString(UTF_8).equals("# Kindle 阅读笔记 · 1 条\n\n## 海/岛 · 甲\n\n"
                + "### 1 · 划线 · 第一章\n\n> 云\\[帆\\]\n> \\# 归航\n\n"));
        out.reset();
        all.write(out);
        check(out.toString(UTF_8).equals("Kindle 阅读笔记 · 2 条\n\n海/岛 · 甲\n\n"
                + "1 · 划线 · 第一章\n\n云[帆]\n# 归航\n\n海/岛 · 乙\n\n"
                + "2 · 笔记\n\n海风\n\n笔记　1. <潮汐>\n\n"));
        try {
            new BoxNotes.Export(List.of(), false);
            throw new AssertionError("export of empty selection");
        } catch (IllegalArgumentException expected) { }
        System.out.println("PASS LegadoBox selection snapshot, identical titles, Markdown and TXT");
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
