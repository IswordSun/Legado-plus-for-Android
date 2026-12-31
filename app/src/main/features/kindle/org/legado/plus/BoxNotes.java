// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.legado.plus.ReaderNotes.fold;
import static org.legado.plus.ReaderNotes.text;

/** A read-only snapshot of /api/annotations. No path, raw chapter or sync revision is exported. */
final class BoxNotes {
    record Book(String id, String title, String author) {
        String caption() { return author.isEmpty() ? title : title + " · " + author; }
    }

    record Item(Book book, String chapter, String kind, String quote, String note) {
        String detail() {
            return quote + (quote.isEmpty() || note.isEmpty() ? "" : "\n\n") +
                    (note.isEmpty() ? "" : "笔记　" + note);
        }
    }

    final List<Book> books;
    final List<Item> items;
    final Book scope;

    private static String display(JSONObject row, String key, String fallback) {
        String name = row.optString(key, "").trim();
        if (name.equals(row.optString("bookId")) || name.equals(row.optString("id"))
                || name.startsWith("/") || name.startsWith("file:"))
            return fallback;
        return ReaderNotes.label(name, fallback);
    }

    BoxNotes(JSONObject response, String requestedId) throws JSONException {
        if (requestedId == null) scope = null;
        else {
            JSONObject book = response.getJSONObject("book");
            if (!requestedId.equals(book.getString("id"))) throw new JSONException("unexpected book");
            scope = new Book(requestedId, display(book, "name", "未命名书籍"), display(book, "author", ""));
        }
        JSONArray rows = response.getJSONArray("items");
        if (response.optInt("total", rows.length()) != rows.length()) throw new JSONException("incomplete annotations");
        LinkedHashMap<String,Book> unique = new LinkedHashMap<>();
        items = new ArrayList<>(rows.length());
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            String type = row.getString("kind");
            if ("bookmark".equals(type)) continue;
            if (!"highlight".equals(type) && !"note".equals(type)) throw new JSONException("unsupported annotation");
            String quote = row.optString("quote", ""), note = row.optString("note", "");
            if (quote.isEmpty() && note.isEmpty()) continue;
            String id = scope == null ? row.getString("bookId") : scope.id;
            if (id.isEmpty()) throw new JSONException("missing book");
            Book book = scope == null ? unique.get(id) : scope;
            if (book == null) {
                book = new Book(id, display(row, "bookName", "未命名书籍"), display(row, "author", ""));
                unique.put(id, book);
            }
            items.add(new Item(book, display(row, "chapterTitle", ""),
                    "note".equals(type) || !note.isEmpty() ? "笔记" : "划线", quote, note));
        }
        books = new ArrayList<>(unique.values());
    }

    List<Item> filter(String bookId, String kind, String query) {
        String key = fold(query.trim());
        List<Item> found = new ArrayList<>();
        for (Item item : items) {
            if (!bookId.isEmpty() && !item.book.id.equals(bookId)) continue;
            if (!"全部".equals(kind) && !item.kind.equals(kind)) continue;
            if (key.isEmpty() || fold(item.book.title).contains(key) || fold(item.book.author).contains(key)
                    || fold(item.chapter).contains(key) || fold(item.quote).contains(key) || fold(item.note).contains(key))
                found.add(item);
        }
        return found;
    }

    /** The picker may return after a rotation. Freeze exactly the results the reader saw. */
    record Export(List<Item> rows, boolean markdown) {
        Export {
            rows = new ArrayList<>(rows);
            if (rows.isEmpty()) throw new IllegalArgumentException("empty selection");
        }

        String filename() {
            Book first = rows.get(0).book;
            for (Item row : rows)
                if (!row.book.equals(first)) return ReaderNotes.filename("Kindle", markdown);
            return ReaderNotes.filename(first.title, markdown);
        }

        void write(OutputStream out) throws IOException {
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, UTF_8));
            text(writer, markdown ? "# " : "", "Kindle 阅读笔记 · " + rows.size() + " 条", markdown);
            Book previous = null;
            int number = 0;
            for (Item item : rows) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                if (!item.book.equals(previous)) {
                    text(writer, markdown ? "## " : "", item.book.caption(), markdown);
                    previous = item.book;
                }
                String heading = (++number) + " · " + item.kind + (item.chapter.isEmpty() ? "" : " · " + item.chapter);
                text(writer, markdown ? "### " : "", heading, markdown);
                if (!item.quote.isEmpty()) text(writer, markdown ? "> " : "", item.quote, markdown);
                if (!item.note.isEmpty()) text(writer, "笔记　", item.note, markdown);
            }
            writer.flush();
        }
    }
}
