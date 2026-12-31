// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.net.URL;
import java.util.HashMap;

public final class CatalogLinkTest {
    private static String id(String path) throws Exception {
        return CatalogLink.identity(new URL("https://books.invalid"+path));
    }
    private static void check(boolean value) {
        if(!value) throw new AssertionError();
    }
    public static void main(String[] args) throws Exception {
        volumes();
        String file="/0081/50016/vol.epub";
        String first=id(file+"?sign=old&expires=1#page");
        check(first.equals(id(file+"?expires=2&sign=new")));
        check(first.equals(id(file)));
        check(!first.equals(id("/0081/50016/vol.mobi?sign=new")));
        check(!first.equals(id("/0081/50017/vol.epub?sign=new")));
        check(!first.equals(id("/0082/50016/vol.epub?sign=new")));
        check(!first.equals(id(file+"?sign=new&revision=2")));
        check(!first.equals(CatalogLink.identity(new URL("https://other.invalid"+file+"?sign=old"))));
        String query="/attachment?bookId=888&volId=11&format=cbz";
        check(id(query+"&signature=v1").equals(id(query+"&signature=v2")));
        check(!id(query+"&token=v1").equals(id(query+"&token=v2&lang=zh")));
        check(!id(query+"&token=v1").equals(id(query.replace("888","889")+"&token=v2")));
        check(!id(query+"&token=v1").equals(id(query.replace("11","12")+"&token=v2")));
        check(!id(query+"&token=v1").equals(id(query.replace("cbz","pdf")+"&token=v2")));
        for(String ambiguous:new String[]{"/download?format=cbz","/123/vol.cbz?format=cbz",
                "/download?bookId=888&volId=11",query+"&volId=11",query+"&format=pdf",
                "/download?bookId=888&volId=abc&format=pdf","/download?id=888&format=cbz"}) {
            check(!id(ambiguous+"&token=a").equals(id(ambiguous+"&token=b")));
        }
        String edition="/dl/777/abcd1234?ext=epub";
        check(id(edition+"&timestamp=1").equals(id(edition+"&timestamp=2")));
        check(!id(edition+"&timestamp=1").equals(id(edition.replace("abcd","dcba")+"&timestamp=2")));
        check(!id(file+"?token=x&edition=a%26b").equals(id(file+"?token=x&edition=a&b")));
        URL original=new URL("https://books.invalid"+file+"?expires=1&sign=A%2BB#page");
        check(CatalogLink.identity(original).equals(first));
        check(CatalogLink.exact(original).endsWith("?expires=1&sign=A%2BB"));
        var history=new HashMap<String,String>();
        history.put(Wire.digest("https://books.invalid"+file+"?expires=1&sign=A%2BB"),"old");
        check("old".equals(CatalogHistory.receipt(history,first,original)));
        URL next=new URL("https://books.invalid"+file+"?expires=2&sign=fixture");
        check(CatalogHistory.receipt(history,first,next)==null);
        history.put(Wire.digest(first),"new");
        check("new".equals(CatalogHistory.receipt(history,first,original)));
        check("new".equals(CatalogHistory.receipt(history,first,next)));
        System.out.println("PASS stable catalog links, legacy receipts, opaque fallback, edition and format separation");
    }

    private static void volumes() {
        for(String s:new String[]{"第一卷","第２巻","卷03","Vol. 7","VOLUME_01","單行本"})
            check(VolumeSelection.kind(s).equals("单行本"));
        for(String s:new String[]{"第 08 话","第十話","CH.001","第２回","Episode-2"})
            check(VolumeSelection.kind(s).equals("单话"));
        for(String s:new String[]{"番外第1话","特别篇","外傳","Extra 03"})
            check(VolumeSelection.kind(s).equals("番外"));
        check(VolumeSelection.kind("Beach2.cbz").equals("其他"));
        VolumeSelection s=new VolumeSelection(2);
        s.add("第一卷","one.cbz",true);
        s.add("第二卷","two.cbz",false);
        s.add("第1話","chapter.epub",false);
        s.add("番外","",false);
        s.filter("单行本","CBZ");
        check(s.shown()==2 && s.action().equals("只选未下载"));
        s.toggle();
        check(s.chosen(1) && !s.chosen(0));
        s.filter("单话","CBZ");
        check(s.shown()==0 && !s.canToggle() && !s.select(0,true));
        s.filter("单话","EPUB");
        s.toggle();
        check(s.total()==2 && s.chosen(2) && s.chosen(1));
        s.filter("番外","未知格式");
        check(!s.canToggle() && !s.select(3,true));
        s.filter("单行本","CBZ");
        s.toggle();
        check(s.total()==1 && s.chosen(2));
        s.filter(VolumeSelection.ALL_KINDS,VolumeSelection.ALL_FORMATS);
        check(s.shown()==4 && s.select(3,true) && !s.select(1,true));
        System.out.println("PASS mixed comic types, formats, hidden selection, missing only and cap");
    }
}
