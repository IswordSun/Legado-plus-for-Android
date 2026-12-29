// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.net.URL;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** For local comparisons only. The HTTP client always receives the unmodified URL. */
final class CatalogLink {
    private static final Pattern NUMBER=Pattern.compile("[0-9]{1,24}");
    private static final Pattern EDITION=Pattern.compile("[A-Za-z0-9_-]{4,128}");
    private static final Pattern FORMAT=Pattern.compile("(?i)epub|mobi|azw3|cbz|pdf");
    private CatalogLink() {}

    static String exact(URL url) {
        String raw=url.toExternalForm();
        int fragment=raw.indexOf('#');
        return fragment<0?raw:raw.substring(0,fragment);
    }

    static String identity(URL url) {
        String raw=exact(url), query=url.getQuery();
        if(query==null || query.isEmpty() || query.length()>16384) return raw;
        String[] path=url.getPath().split("/",-1);
        int n=path.length;
        String file=path[n-1];
        int dot=file.lastIndexOf('.');
        boolean typed=dot>0 && FORMAT.matcher(file.substring(dot+1)).matches();
        // A series/volume/file route or a book/edition route carries its own identity.
        boolean volumePath=n>=4 && NUMBER.matcher(path[n-3]).matches() && NUMBER.matcher(path[n-2]).matches();
        boolean editionPath=n>=4 && path[n-3].equals("dl") && NUMBER.matcher(path[n-2]).matches()
                && EDITION.matcher(file).matches();
        boolean book=false, volume=false, edition=false, format=false, changed=false;
        StringJoiner keep=new StringJoiner("&");
        for(String part:query.split("&",-1)) {
            int eq=part.indexOf('=');
            if(eq<=0 || eq==part.length()-1 || part.indexOf(';')>=0) return raw;
            String name=part.substring(0,eq).toLowerCase(Locale.ROOT);
            String value=part.substring(eq+1);
            switch(name) {
                case "sign","signature","expires","token","timestamp" -> {
                    changed=true;
                    continue;
                }
                case "bookid","book_id" -> {
                    if(book || !NUMBER.matcher(value).matches()) return raw;
                    book=true;
                }
                case "volid","volumeid","vol_id","volume_id" -> {
                    if(volume || !NUMBER.matcher(value).matches()) return raw;
                    volume=true;
                }
                case "hash","bookhash","book_hash" -> {
                    if(edition || !EDITION.matcher(value).matches()) return raw;
                    edition=true;
                }
                case "format","ext" -> {
                    if(format || !FORMAT.matcher(value).matches()) return raw;
                    format=true;
                }
            }
            // Preserve the raw spelling, order and all other selectors, including language and revision.
            keep.add(part);
        }
        if(!changed || !(typed || format) || !(volumePath || editionPath || book && (volume || edition)))
            return raw;
        return raw.substring(0,raw.indexOf('?'))+(keep.length()==0?"":"?"+keep);
    }
}
