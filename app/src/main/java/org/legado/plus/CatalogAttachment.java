// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.net.Uri;
import java.io.IOException;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A file's name can arrive only with the body. Never issue a separate probe for it. */
final class CatalogAttachment {
    private static final Pattern EXTENSION=Pattern.compile("(?i).+\\.("+Publication.TYPES+"|fb2\\.zip)$");
    private static final Pattern PARAM=Pattern.compile(
            "(?i);\\s*(filename\\*?)\\s*=\\s*(?:\"((?:[^\"\\\\]++|\\\\.)*+)\"|([^;]*))");
    private static final Pattern ROUTE=Pattern.compile(
            "(?i)(?:^|/)(?:attachment|download|dl)(?:\\.php)?(?:/[^/].*|/?)$");

    private CatalogAttachment() {}

    static boolean isFile(URL url) {
        return !nameInPath(url).isEmpty();
    }

    static boolean isDownload(URL url) {
        String path=url.getPath();
        return ROUTE.matcher(path).find() && (url.getQuery()!=null ||
                !path.matches("(?i).*/(attachment|download|dl)(\\.php)?/?"));
    }

    static String label(String name) {
        if(name==null) return "";
        return name.replaceAll("[\\p{Cntrl}\\p{Cf}]+"," ").trim();
    }

    static String valid(String name) {
        String cleaned=label(name).replace('\\','/');
        cleaned=cleaned.substring(cleaned.lastIndexOf('/')+1).trim();
        if(cleaned.length()>250 || !EXTENSION.matcher(cleaned).matches() ||
                cleaned.toLowerCase(Locale.ROOT).endsWith(".html")) return "";
        return cleaned;
    }

    static String nameInPath(URL url) {
        return valid(Uri.parse(url.toExternalForm()).getLastPathSegment());
    }

    // Prefer UTF-8 filename* over the ASCII fallback, irrespective of parameter order.
    private static String headerName(String disposition) {
        if(disposition==null || disposition.length()>8192) return "";
        Matcher m=PARAM.matcher(disposition);
        String fallback="";
        while(m.find()) {
            String arg=m.group(2)!=null?m.group(2).replace("\\\"","\""):m.group(3).trim();
            if(m.group(1).endsWith("*")) {
                int end=arg.indexOf('\'',6);
                if(end<6 || !arg.regionMatches(true,0,"UTF-8'",0,6)) continue;
                String decoded=Uri.decode(arg.substring(end+1));
                if(decoded.indexOf('\ufffd')<0 && !valid(decoded).isEmpty()) return valid(decoded);
            } else fallback=valid(arg);
        }
        return fallback;
    }

    static String resolve(URL url,String disposition,String hint,String mime) throws IOException {
        String result=headerName(disposition);
        if(result.isEmpty()) result=valid(hint);
        if(result.isEmpty()) result=nameInPath(url);
        if(!result.isEmpty()) return result;
        String type=String.valueOf(mime).split(";",2)[0].trim().toLowerCase(Locale.ROOT);
        return switch(type) {
            case "application/epub+zip" -> "电子书.epub";
            case "application/pdf" -> "电子书.pdf";
            case "application/vnd.comicbook+zip","application/x-cbz" -> "漫画.cbz";
            case "application/x-mobipocket-ebook" -> "电子书.mobi";
            default -> throw new IOException("站点未提供可识别的图书格式");
        };
    }
}
