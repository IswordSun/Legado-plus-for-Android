// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.net.URI;
import java.net.URLEncoder;
import java.io.UnsupportedEncodingException;

/** Explicit opt-in to browsing a site instead of running native extraction rules. */
final class WebSource {
    private static final String KEY="{{key}}";
    final String host,login,library,shelf;
    final int desktopWidth;
    private final String template;

    WebSource(String home,String search,String login,String library,String shelf,int desktopWidth) {
        host=URI.create(home).getHost();
        if(host==null || !allows(home) || !allows(search.replace(KEY,"test")) ||
                !search.contains(KEY) || !allows(login) ||
                (!library.isEmpty() && !allows(library)) || (!shelf.isEmpty() && !allows(shelf)) ||
                (desktopWidth!=0 && (desktopWidth<320 || desktopWidth>2560)))
            throw new IllegalArgumentException("Invalid web source");
        this.template=search;
        this.login=login;
        this.library=library;
        this.shelf=shelf;
        this.desktopWidth=desktopWidth;
    }

    String search(String query) {
        String term=query.trim();
        if(term.isEmpty() || term.equals(".") || term.equals("..")) return null;
        try {
            return template.replace(KEY,URLEncoder.encode(term,"UTF-8").replace("+","%20"));
        } catch(UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    boolean allows(String address) {
        if(address==null || address.indexOf('\\')>=0) return false;
        try {
            URI uri=URI.create(address);
            return "https".equalsIgnoreCase(uri.getScheme()) && host.equalsIgnoreCase(uri.getHost())
                    && uri.getRawUserInfo()==null && (uri.getPort()==-1 || uri.getPort()==443);
        } catch(IllegalArgumentException malformed) { return false; }
    }
}
