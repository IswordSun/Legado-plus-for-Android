// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.util.Arrays;
import java.util.Locale;

/** Kindle stores offsets in the original UTF-8 chapter, including its title.
 * Android's selection and layout positions refer to UTF-16 in the visible text. */
final class TxtPosition {
    final String owner, chapter, document, raw, body;
    private final byte[] utf8;
    private final int[] boundaries;
    private final int hidden;
    private final boolean fixed;

    TxtPosition(String id, int index, String title, String text) {
        this(id, index, title, text, false);
    }

    TxtPosition(String id, int index, String title, String text, boolean rich) {
        this(id,index,title,text,rich,false);
    }

    TxtPosition(String id, int index, String title, String text, boolean rich, boolean fixed) {
        this(id, id + "/" + index, title, text, rich, fixed);
    }

    TxtPosition(String id, String url, String title, String text, boolean rich, boolean fixed) {
        this.fixed = fixed;
        owner = id;
        chapter = url;
        raw = text;
        hidden = rich ? 0 : bodyStart(text,title);
        body = text.substring(hidden);
        utf8 = text.getBytes(UTF_8);
        // A fixed page has a synthetic image placeholder, not chapter text.
        document = hash(fixed ? id.getBytes(UTF_8) : utf8);
        boundaries = new int[text.length() + 1];
        int pos = 0;
        for (int i = 0; i < text.length(); i++) {
            int cp = text.codePointAt(i);
            if (cp > 0xffff) boundaries[++i] = pos + 2; // Invalid midway surrogate, rejected below.
            pos += cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            boundaries[i + 1] = pos;
        }
    }

    static int bodyStart(String text,String title) {
        int newline=text.indexOf('\n');
        return newline>=0 && TxtIndex.trim(text.substring(0,newline)).equals(title)?newline+1:0;
    }

    static String hash(byte[] utf8) {
        // kl_core_reader_text_hash uses FNV-1a over the unmodified chapter.
        long hash = 0xcbf29ce484222325L;
        for (byte b : utf8) hash = (hash ^ (b & 255)) * 0x100000001b3L;
        return String.format(Locale.ROOT, "%016x", hash);
    }

    int bytes(int offset) {
        if (offset < 0 || offset > body.length()) return -1;
        int n = boundaries[hidden + offset];
        return valid(n) ? n : -1;
    }

    int offset(int bytes) {
        if (!valid(bytes)) return -1;
        int at = Arrays.binarySearch(boundaries, bytes);
        return at < 0 ? -1 : Math.max(0, at - hidden);
    }

    private boolean valid(int n) {
        return n >= 0 && (n == utf8.length || n < utf8.length && (utf8[n] & 0xc0) != 0x80);
    }

    String before(int bytes) {
        if (!valid(bytes)) return "";
        int from = Math.max(bytes - 48, 0);
        while (!valid(from)) from++;
        return new String(utf8, from, bytes - from, UTF_8);
    }

    String after(int bytes) { return fixed ? "" : following(bytes, 48); }
    String bookmarkQuote(int bytes) { return fixed ? "" : following(bytes, 96); }

    String context(int bytes) {
        return bytes <= 0 || utf8.length - bytes < 24 ? "" : following(bytes, 96);
    }

    private String following(int bytes, int limit) {
        if (!valid(bytes)) return "";
        int end = Math.min(utf8.length, bytes + limit);
        while (!valid(end)) end--;
        return new String(utf8, bytes, end - bytes, UTF_8);
    }

    // As in kl_book_restore, only a unique, sufficiently long excerpt can
    // relocate a position after a change of document. Never guess by percentage.
    int locate(String fingerprint, int bytes, String context) {
        if (bytes == 0 || document.equals(fingerprint)) return offset(bytes);
        int size = context.getBytes(UTF_8).length;
        if (size < 24 || size > 96) return -1;
        int first = raw.indexOf(context);
        if (first < 0 || raw.indexOf(context, first + 1) >= 0) return -1;
        return Math.max(0, first - hidden);
    }
}
