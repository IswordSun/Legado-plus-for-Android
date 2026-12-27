package org.legado.plus;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class Stories {
    static final String[] TITLES={"海岛来信","山野手记","橘子汽水","月球旅店","雨停以前","风过田野","春日邮局"};
    static final String[] TYPES={"岛屿故事","自然随笔","青春小说","科幻短篇","城市故事","乡野散文","生活随笔"};

    static String id(int i) { return "plus-story-"+i; }
    static int index(String id) {
        for (int i=0; i<TITLES.length; i++) if (id(i).equals(id)) return i;
        return -1;
    }

    static Books.Book add(Context c,Books books,int i) throws IOException {
        try (InputStream input=c.getAssets().open("stories/"+i+".txt")) {
            ByteArrayOutputStream text=new ByteArrayOutputStream();
            byte[] buffer=new byte[4096];
            for (int n; (n=input.read(buffer))!=-1;) text.write(buffer,0,n);
            return books.addText(id(i),TITLES[i],"",new String(text.toByteArray(),StandardCharsets.UTF_8));
        }
    }
}
