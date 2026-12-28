package org.legado.companion;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reduce a first-party link to a public identifier. Never hand a URL to the Kindle. */
final class ShelfReference {
    private static final Pattern BOOK = Pattern.compile("/page/([0-9]{1,24})/?");
    private static final Pattern CHAPTER = Pattern.compile("/reader/([0-9]{1,24})/?");
    private static final Pattern HIDDEN = Pattern.compile("[\\p{Cc}\\u202a-\\u202e\\u2066-\\u2069]");

    static boolean validTitle(String title) {
        return !title.trim().isEmpty() && title.getBytes(StandardCharsets.UTF_8).length <= 192
                && !title.contains("://") && !HIDDEN.matcher(title).find();
    }

    static String id(String address, String authority, boolean chapter) {
        try {
            URI uri = URI.create(address.trim());
            if (!"https".equals(uri.getScheme()) || uri.getRawUserInfo() != null ||
                    !authority.equals(uri.getRawAuthority())) return "";
            Matcher m = (chapter ? CHAPTER : BOOK).matcher(uri.getRawPath());
            return m.matches() ? m.group(1) : "";
        } catch (IllegalArgumentException invalid) {
            return "";
        }
    }
}
