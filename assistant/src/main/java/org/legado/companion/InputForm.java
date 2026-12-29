package org.legado.companion;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/** Fixed keyboard protocol. The reader can supply a label, never controls or actions. */
final class InputForm {
    // Match kl_source_caption: leading decorations are omitted on e-ink displays.
    static String caption(String name) {
        int i=0;
        while(i<name.length()) {
            int cp=name.codePointAt(i);
            if(!((cp>=0x1f000 && cp<=0x1faff) || (cp>=0x2600 && cp<=0x27bf) ||
                    (cp>=0x2b00 && cp<=0x2bff) || cp==0xfe0f || cp==0xfe0e ||
                    cp==0x200d || cp==' ' || cp==0x3000)) break;
            i+=Character.charCount(cp);
        }
        return name.substring(i).trim();
    }

    static void checkSource(String name, String revision) {
        if (name.trim().isEmpty() || name.length() > 255 || !revision.matches("[0-9a-f]{8}") ||
                name.codePoints().anyMatch(c -> Character.isISOControl(c) ||
                        Character.getType(c) == Character.FORMAT ||
                        Character.getType(c) == Character.LINE_SEPARATOR ||
                        Character.getType(c) == Character.PARAGRAPH_SEPARATOR))
            throw new IllegalArgumentException();
    }

    static boolean valid(CharSequence field) {
        if (field.length() > 1024) return false;
        int bytes = 0;
        boolean present = false;
        for (int i = 0; i < field.length();) {
            int c = Character.codePointAt(field, i);
            if (Character.isISOControl(c) || Character.getType(c) == Character.SURROGATE) return false;
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c)) present = true;
            bytes += c < 128 ? 1 : c < 2048 ? 2 : c < 65536 ? 3 : 4;
            i += Character.charCount(c);
        }
        return present && bytes <= 1024;
    }

    // Control characters are rejected above. Only quotes and backslashes need escaping.
    private static void append(CharBuffer buffer, CharSequence field) {
        for (int i = 0; i < field.length(); i++) {
            char c = field.charAt(i);
            if (c == '"' || c == '\\') buffer.put('\\');
            buffer.put(c);
        }
    }

    /** Encrypt directly from the two UI edit buffers. No immutable password String or
     *  plaintext login data is handed to the background queue. */
    static byte[] seal(Pairing pair, CharSequence account, CharSequence password, boolean login)
            throws GeneralSecurityException {
        if (!pair.input || !valid(account) || !valid(password)) throw new IllegalArgumentException();
        CharBuffer form = CharBuffer.allocate(2 * 2048 + 128);
        ByteBuffer bytes = ByteBuffer.allocate(form.capacity());
        try {
            form.put("{\"op\":\"").put(login ? "login" : "fill").put("\",\"seq\":2,\"account\":\"");
            append(form, account);
            form.put("\",\"password\":\"");
            append(form, password);
            form.put("\"}");
            form.flip();
            if (!StandardCharsets.UTF_8.newEncoder().encode(form, bytes, true).isUnderflow())
                throw new IllegalArgumentException();
            return ReadingFrame.request(pair, bytes.array(), bytes.position());
        } finally {
            Arrays.fill(form.array(), '\0');
            Arrays.fill(bytes.array(), (byte)0);
        }
    }
}
