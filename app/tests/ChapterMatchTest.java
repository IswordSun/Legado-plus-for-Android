// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.List;

public final class ChapterMatchTest {
    static void check(boolean value) {
        if(!value) throw new AssertionError();
    }
    static TxtPosition position(String text) { return new TxtPosition("edition",0,"海风",text); }
    public static void main(String[] args) {
        var a=List.of("开篇","来信","海 风","尾声");
        var b=List.of("序","来信","岔路","开篇","来信","海风","尾声");
        check(new ChapterMatch(a,b).map(1)==4);
        check(new ChapterMatch(b,a).map(5)==2);
        check(new ChapterMatch(b,a).map(1)==-1);
        check(new ChapterMatch(b,a).map(6)==3);
        check(new ChapterMatch(a,List.of("开篇","来信","海风","开篇","来信","海风")).map(1)==-1);
        check(new ChapterMatch(List.of("开篇","来信","海风","来信","海风"),a).map(3)==-1);
        check(new ChapterMatch(List.of("海风"),List.of("第一章")).map(0)==-1);
        String prefix="海风\n这里有一只海鸥🌊。\n";
        String quote="来信中写着一盏灯的故事，故事里有漫长的海岸。";
        String text=prefix+quote,extra="前面的文字有补录。";
        TxtPosition from=position(text), to=position(extra+text);
        int p=prefix.length();
        check(ChapterMatch.passage(from,p-3,to)==p+extra.length());
        check(ChapterMatch.passage(to,p+extra.length(),from)==p-3);
        check(ChapterMatch.passage(from,p-3,from)==p-3);
        check(ChapterMatch.passage(from,p-3,position(extra+text+quote))==-1);
        check(ChapterMatch.passage(from,p-3,position("完全不同的版本。"))==-1);
        check(ChapterMatch.passage(from,from.body.length()-1,to)==extra.length()+text.length()-1);
        check(ChapterMatch.passage(from,from.body.indexOf("🌊")+1,to)==-1);
        check(ChapterMatch.passage(position("短句"),1,position("还有短句"))==-1);
        check(ChapterMatch.passage(from,0,to)==0);
        System.out.println("Chapter alignment and Unicode passage relocation passed");
    }
}
