package org.legado.companion;

import java.net.URI;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only the three pairing formats emitted by Kindle. Manual entry is PIN only. */
final class Pairing {
    private static final Pattern ADDRESS = Pattern.compile(
        "http://([0-9]{1,3}(?:\\.[0-9]{1,3}){3}):([1-9][0-9]{0,4})/#" +
        "(?:([0-9]{8})|(read1|input1)\\.([a-zA-Z0-9_-]{43}))");
    private static final Pattern DOMAIN = Pattern.compile(
        "(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?\\.)+[a-zA-Z]{2,63}");
    final String ip, endpoint, pin;
    final byte[] key;
    final boolean input;

    private Pairing(Matcher match) {
        ip = match.group(1);
        endpoint = "http://" + ip + ":" + match.group(2);
        pin = match.group(3);
        input = "input1".equals(match.group(4));
        String raw = match.group(5);
        key = raw == null ? null : Base64.getUrlDecoder().decode(raw);
        if (raw != null && !raw.equals(Base64.getUrlEncoder().withoutPadding().encodeToString(key)))
            throw new IllegalArgumentException();
    }

    static Pairing parse(String input, boolean lab) {
        Matcher m = ADDRESS.matcher(input);
        if (!m.matches() || Integer.parseInt(m.group(2)) > 65535 ||
            Integer.parseInt(m.group(2)) < 1024) throw new IllegalArgumentException();
        String[] parts = m.group(1).split("\\.");
        for (String part : parts)
            if (Integer.parseInt(part) > 255 || (part.length() > 1 && part.startsWith("0")))
                throw new IllegalArgumentException();
        int a = Integer.parseInt(parts[0]), b = Integer.parseInt(parts[1]);
        if (lab ? !"127.0.0.1".equals(m.group(1)) :
            !(a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)))
            throw new IllegalArgumentException();
        return new Pairing(m);
    }

    static String checkTarget(String target, String expectedHost, boolean lab) {
        if (target.length() > 1024 || !target.startsWith("https://") || expectedHost.length() > 48)
            throw new IllegalArgumentException();
        URI url = URI.create(target);
        String host = url.getHost();
        if (host == null || !DOMAIN.matcher(host).matches() || url.getRawUserInfo() != null ||
            !expectedHost.equals(url.getRawAuthority()) || url.getPort() == 0 || url.getPort() > 65535 ||
            !expectedHost.equals(host + (url.getPort() == -1 ? "" : ":" + url.getPort())) ||
            host.endsWith(".local") || host.endsWith(".localhost") ||
            !host.equals(host.toLowerCase(java.util.Locale.ROOT)) ||
            (lab && !"login.example.invalid".equals(host))) throw new IllegalArgumentException();
        return target;
    }

    // The initial portal URL has already passed checkTarget. Apply this check
    // again to every in-app navigation, including the port and lab remapping.
    static boolean sameLoginSite(String url, String authority) {
        if (url == null || authority == null || !url.startsWith("https://")) return false;
        try {
            URI page=URI.create(url);
            return page.getHost()!=null && page.getRawUserInfo()==null &&
                    authority.equals(page.getRawAuthority());
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }
}
