// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/** Per-reader chapter labels. Filtering, editing and export never load chapters. */
final class ReaderNotes {
    record Item(Marks.Entry entry, int chapter, int section, String title, String kind, boolean fixed) {}
    private record Outline(String address, String document, ChapterStops.Ranges bytes) {}
    private final ConcurrentHashMap<Integer,Outline> outlines = new ConcurrentHashMap<>();

    // Keep only offsets and labels, never the text, illustration data or parsed book.
    void remember(int chapter, TxtPosition page, ChapterStops.Ranges ranges) {
        if (ranges.labels != null)
            outlines.put(chapter, new Outline(page.chapter, page.document, ranges.byteRanges(page)));
    }

    // Called on the book worker. A sync can bring in notes for a shared spine
    // that the reader hasn't visited. Open only those spines, once per batch.
    void prepare(Books books, Books.Book book, ChapterStops stops, List<Marks.Entry> entries) {
        if (!book.rich || stops == null || entries.isEmpty()) return;
        TreeSet<Integer> pending = new TreeSet<>();
        for (Marks.Entry mark : entries) {
            int index = book.markIndex(mark);
            if (stops.shared(index) && !book.fixed(index) && !outlines.containsKey(index))
                pending.add(index);
        }
        if (pending.isEmpty()) return;
        try (Books.SearchSession reader = books.openSearch(book)) {
            for (int index : pending) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    var doc = reader.page(index);
                    TxtPosition page = new TxtPosition(book.id, book.address(index), "",
                            doc.optString("text"), true, false);
                    remember(index, page, stops.ranges(index, page, doc));
                } catch (IOException unreadable) {
                    if (reader.closed()) return;
                }
            }
        } catch (IOException unavailable) {
            // The original catalogue title still lets the user read/export the note.
        }
    }

    private static final Comparator<Item> ORDER = Comparator
            .comparingInt((Item item) -> item.chapter < 0 ? Integer.MAX_VALUE : item.chapter)
            .thenComparingInt(item -> item.entry.start);

    static String label(String name, String fallback) {
        // A stale or malformed catalogue can use a signed URL as its title.
        if (name == null || name.trim().isEmpty() || name.contains("://") || name.trim().startsWith("//"))
            return fallback;
        return name;
    }

    List<Item> items(Books.Book book, List<String> titles, List<Marks.Entry> entries) {
        List<Item> result = new ArrayList<>(entries.size());
        for (Marks.Entry entry : entries) {
            // markIndex uses loadedIndex online and translates the physical
            // spine of merged title pages locally. Keep non-linear appendices.
            int index = book.markIndex(entry);
            if (index < 0 || index >= book.count || index >= titles.size()) index = -1;
            String name = index < 0 ? "其他摘录" : label(titles.get(index),
                    index >= book.linearCount ? "附页 " + (index - book.linearCount + 1) : "第 " + (index + 1) + " 章");
            int section = -1;
            Outline outline = outlines.get(index);
            if (outline != null && entry.chapter.equals(outline.address) && entry.matchesDocument(outline.document)) {
                section = outline.bytes.slot(entry.start);
                name = label(outline.bytes.label(section, name), name);
            }
            String kind = entry.bookmark() ? "书签" : entry.note.isEmpty() ? "划线" : "笔记";
            result.add(new Item(entry, index, section, name, kind, index>=0 && book.fixed(index)));
        }
        result.sort(ORDER);
        return result;
    }

    // Match the Kindle reader's literal ASCII folding, independent of locale.
    static String fold(String s) {
        char[] copy = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (copy == null) copy = s.toCharArray();
                copy[i] = (char)(c + ('a' - 'A'));
            }
        }
        return copy == null ? s : new String(copy);
    }

    static List<Item> filter(List<Item> items, String kind, String query) {
        String needle = fold(query.trim());
        boolean ascii = false;
        for (int i = 0; i < needle.length() && !ascii; i++)
            ascii = needle.charAt(i) >= 'a' && needle.charAt(i) <= 'z';
        List<Item> selected = new ArrayList<>();
        for (Item item : items) {
            if (!"全部".equals(kind) && !item.kind.equals(kind)) continue;
            if (needle.isEmpty() || contains(item.title, needle, ascii) ||
                    contains(item.entry.quote, needle, ascii) || contains(item.entry.note, needle, ascii))
                selected.add(item);
        }
        return selected;
    }

    private static boolean contains(String value, String needle, boolean ascii) {
        return (ascii ? fold(value) : value).contains(needle);
    }

    static String filename(Books.Book book, boolean markdown) {
        return filename(book.title, markdown);
    }

    static String filename(String name, boolean markdown) {
        String title = label(name, "阅读笔记").trim();
        StringBuilder stem = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < title.length();) {
            int cp = title.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.SURROGATE ||
                    cp >= 0x202a && cp <= 0x202e || cp >= 0x2066 && cp <= 0x2069 ||
                    "/\\:*?\"<>|.".indexOf(cp) >= 0) cp = '_';
            bytes += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes > 96) break;
            stem.appendCodePoint(cp);
        }
        // ACTION_CREATE_DOCUMENT handles collisions with existing files.
        return stem + "-阅读笔记." + (markdown ? "md" : "txt");
    }

    static void text(Writer out, String prefix, String value, boolean markdown) throws IOException {
        out.write(prefix);
        boolean lineStart = true;
        int digits = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') i++;
                out.write('\n');
                if (markdown && prefix.equals("> ")) out.write(prefix);
                lineStart = true;
                digits = 0;
                continue;
            }
            if (markdown) {
                // Escape inline syntax, raw HTML and block/list markers in
                // multiline notes. Prefix every line of an actual excerpt.
                if ("\\`*_[]<>!#|~&".indexOf(c) >= 0 ||
                        lineStart && "-+=".indexOf(c) >= 0 ||
                        digits > 0 && (c == '.' || c == ')')) out.write('\\');
                if (lineStart || digits > 0) {
                    if (c >= '0' && c <= '9') digits++;
                    else digits = 0;
                    if (c != ' ' && c != '\t') lineStart = false;
                }
            }
            out.write(c);
        }
        out.write("\n\n");
    }

    // Only the display fields are written, never the underlying sync record.
    static void write(OutputStream out, Books.Book book, List<Item> selected,
                      boolean markdown, String kind) throws IOException {
        if (selected.isEmpty()) throw new IOException("没有可导出的记录");
        if (!"全部".equals(kind) && !"书签".equals(kind) && !"划线".equals(kind) && !"笔记".equals(kind))
            throw new IOException("无效的笔记分类");
        List<Item> ordered = new ArrayList<>(selected);
        ordered.sort(ORDER);
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, UTF_8));
        text(writer, markdown ? "# " : "", label(book.title, "阅读笔记"), markdown);
        writer.write(kind + " · " + ordered.size() + " 条\n\n");
        Item previous = null;
        int number = 0;
        for (Item item : ordered) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消导出");
            if (previous == null || item.chapter != previous.chapter || item.section != previous.section) {
                text(writer, markdown ? "## " : "", item.title, markdown);
                previous = item;
            }
            writer.write((markdown ? "### " : "") + (++number) + " · " + item.kind + "\n\n");
            if (!item.entry.quote.isEmpty()) text(writer, markdown ? "> " : "", item.entry.quote, markdown);
            if (!item.entry.note.isEmpty()) text(writer, "笔记　", item.entry.note, markdown);
        }
        writer.flush(); // The document provider's stream belongs to the caller.
    }
}
