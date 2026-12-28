// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.List;
import java.util.Locale;
import static java.nio.charset.StandardCharsets.UTF_8;

/** As in the Kindle reader, repeated titles must match in both directions. */
final class ChapterMatch {
    static String key(String name) {
        StringBuilder clean=new StringBuilder(name.length());
        name.codePoints().filter(c->!Character.isWhitespace(c) && !Character.isSpaceChar(c))
            .forEach(clean::appendCodePoint);
        return clean.toString().toLowerCase(Locale.ROOT);
    }
    private final String[] before, after;
    ChapterMatch(List<String> from,List<String> to) {
        before=from.stream().map(ChapterMatch::key).toArray(String[]::new);
        after=to.stream().map(ChapterMatch::key).toArray(String[]::new);
    }
    int map(int i) {
        int target=find(before,after,i);
        return target>=0 && find(after,before,target)==i ? target : -1;
    }
    private static int find(String[] old,String[] next,int from) {
        String name=old[from];
        if(name.isEmpty()) return -1;
        int high=0,best=-1,only=-1,hits=0;
        for(int i=0;i<next.length;i++) {
            if(!name.equals(next[i])) continue;
            only=i;
            hits++;
            int score=0;
            if(from>0 && i>0 && !old[from-1].isEmpty() && old[from-1].equals(next[i-1])) score++;
            if(from+1<old.length && i+1<next.length && !old[from+1].isEmpty() && old[from+1].equals(next[i+1])) score++;
            if(score>high) { high=score; best=i; }
            else if(score==high) best=-1;
        }
        if(hits==1) {
            for(int i=0;i<old.length;i++) if(i!=from && old[i].equals(name)) return best;
            return only;
        }
        return best;
    }

    static int passage(TxtPosition from,int offset,TxtPosition to) {
        if(offset==0) return 0;
        int bytes=from.bytes(offset);
        if(bytes<0) return -1;
        if(from.raw.equals(to.raw)) return to.offset(bytes);
        // Near the end, include preceding characters. A repeated passage in
        // either edition is not a safe anchor even when offsets happen to agree.
        String tail=from.context(bytes);
        String lead=tail.isEmpty()?from.before(bytes):"";
        String quote=lead+(tail.isEmpty()?from.after(bytes):tail);
        if(quote.getBytes(UTF_8).length<24) return -1;
        int old=from.raw.indexOf(quote), now=to.raw.indexOf(quote);
        if(old<0 || now<0 || old!=from.raw.lastIndexOf(quote) || now!=to.raw.lastIndexOf(quote)) return -1;
        int result=now+lead.length()-(to.raw.length()-to.body.length());
        return result>=0 && to.bytes(result)>=0 ? result : -1;
    }
}
