// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.ArrayList;
import java.util.List;
import static org.legado.plus.BoxShelf.*;

/** No device, storage, network or JSON implementation needed. */
public final class BoxShelfTest {
    private static void check(boolean result) {
        if(!result) throw new AssertionError();
    }

    private static Book version(String id,String url,String author,boolean file,boolean cloud) {
        return new Book(id,url,"潮汐 Ｓｅａ",author,"第七章 夜航","隐藏的简介","17%",file,cloud);
    }

    public static void main(String[] args) {
        String url="local://"+"a".repeat(64);
        Book a=version("one",url,"青禾",true,false);
        Book b=version("two","local://"+"b".repeat(64),"林川",true,false);
        Book c=version("remote",url,"云端",true,true);
        check(a.access(true,true)==Access.REMOVED);
        check(a.access(true,false)==Access.REMOVED);
        check(c.access(false,false)==Access.CLOUD);
        check(c.access(false,true)==Access.PHONE);
        check(version("",url,"",true,false).access(false,false)==Access.RECORD);
        check(version("one",url,"",false,false).access(false,false)==Access.RECORD);
        check(version("one",url+"a","",true,false).access(false,true)==Access.RECORD);
        check(version("one","https://example.invalid/","",true,false).access(false,false)==Access.RECORD);
        Row first=new Row(a,a.access(false,true)), second=new Row(b,b.access(false,false));
        List<Row> rows=List.of(first,second);
        check(filter(rows,null,"ＳeA").equals(rows));
        check(filter(rows,null,"青禾　SEA 夜航").equals(List.of(first)));
        check(filter(rows,Access.PHONE,"林川").isEmpty());
        check(filter(rows,Access.DOWNLOAD,"潮汐").equals(List.of(second)));
        check(filter(rows,null,"隐藏的简介").isEmpty());
        check(filter(rows,null,url).isEmpty());
        List<Row> many=new ArrayList<>();
        for(int i=0;i<10000;i++) many.add(i%2==0?first:second);
        check(filter(many,Access.DOWNLOAD,"第七章 sea").size()==5000);
        System.out.println("PASS device shelf search, same-title editions, local availability, hidden and cloud records");
    }
}
