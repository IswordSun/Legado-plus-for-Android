// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

public final class WebSourceTest {
    private static final String BASE="https://books.example";
    private static void check(boolean valid) {
        if(!valid) throw new AssertionError();
    }
    public static void main(String[] args) {
        // The public directory and chapter require full HTML even on a phone.
        for(String path:new String[]{"/page/1234","/reader/5678"})
            check(OnlineRequest.userAgent(BASE,BASE+path).equals("LegadoPlus/1.0"));
        for(String address:new String[]{BASE+"/search?q=a",BASE+".invalid/page/1234",
                BASE+"/cover.jpg","https://reviews.example/reader/1234"})
            check(OnlineRequest.userAgent(BASE,address).contains("Android"));
        check(OnlineRequest.userAgent("",BASE+"/page/1234").contains("Android"));
        WebSource site=new WebSource(BASE,BASE+"/search/{{key}}",BASE+"/login","","",1280);
        for(String query:new String[]{"", "  ", ".", ".."}) check(site.search(query)==null);
        String url=site.search(" 海 +/?# ");
        check(url.equals(BASE+"/search/%E6%B5%B7%20%2B%2F%3F%23"));
        check(site.allows(url));
        for(String page:new String[]{null,"http://books.example","https://books.example.invalid",
                "https://user@books.example","https://books.example:80/",
                "https://books.example\\@example.org/","file:///tmp/foo","intent://test"})
            check(!site.allows(page));
        for(String search:new String[]{BASE+"/search", "https://other.example/{{key}}", "javascript:{{key}}"}) {
            try {
                new WebSource(BASE,search,BASE+"/login","","",0);
                throw new AssertionError("invalid website rule accepted");
            } catch(IllegalArgumentException expected) {}
        }
        System.out.println("PASS imported website routes");
    }
}
