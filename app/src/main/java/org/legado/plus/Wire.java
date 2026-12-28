// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import static java.nio.charset.StandardCharsets.UTF_8;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Kindle's serde_json identity and revision encodings. JSONObject escapes slashes differently. */
final class Wire {
    private static final String HEX = "0123456789abcdef";
    static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(HEX.charAt((b >> 4) & 15)).append(HEX.charAt(b & 15));
        return out.toString();
    }
    private static String hash(String algo, String input) {
        try { return hex(MessageDigest.getInstance(algo).digest(input.getBytes(UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    static String sourceSuffix(String url) { return hash("MD5",url).substring(0,12)+".legado.json"; }
    static String digest(String utf8) { return hash("SHA-256", utf8); }
    static String bindingId(String url) { return bindingId("local-book", url); }
    static String bindingId(String source, String url) {
        return hash("MD5", "[" + quote(source) + "," + quote(url) + "]");
    }
    static JSONObject binding(String url) throws JSONException {
        return new JSONObject().put("source", "local-book").put("bookUrl", url).put("tocUrl", url);
    }
    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': case '\\': b.append('\\').append(c); break;
                case '\b': b.append("\\b"); break;
                case '\t': b.append("\\t"); break;
                case '\n': b.append("\\n"); break;
                case '\f': b.append("\\f"); break;
                case '\r': b.append("\\r"); break;
                default:
                    if (c < 32) b.append("\\u00").append(HEX.charAt(c >> 4)).append(HEX.charAt(c & 15));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }
    static String canonical(Object value) throws JSONException {
        if (value instanceof String) return quote((String)value);
        if (value instanceof JSONObject) {
            JSONObject o = (JSONObject)value;
            TreeSet<String> keys = new TreeSet<>();
            for (Iterator<String> it = o.keys(); it.hasNext();) keys.add(it.next());
            StringBuilder b = new StringBuilder("{");
            for (String k : keys) {
                if (b.length() > 1) b.append(',');
                b.append(quote(k)).append(':').append(canonical(o.get(k)));
            }
            return b.append('}').toString();
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray)value;
            StringBuilder b = new StringBuilder("[");
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) b.append(',');
                b.append(canonical(arr.get(i)));
            }
            return b.append(']').toString();
        }
        return String.valueOf(value);
    }
    // Order is the Rust struct declaration, not sorted map order.
    static String revision(JSONObject a) throws JSONException {
        return digest("{\"chapter\":" + quote(a.getString("chapter")) +
            ",\"document\":" + quote(a.getString("document")) +
            ",\"offset\":" + a.getInt("offset") +
            ",\"context\":" + quote(a.getString("context")) +
            (a.has("finishedChapter") ? ",\"finishedChapter\":" + quote(a.getString("finishedChapter")) : "") + "}");
    }
}
