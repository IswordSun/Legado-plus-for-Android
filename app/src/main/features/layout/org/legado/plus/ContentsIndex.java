// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import java.util.function.IntPredicate;

/** Directory positions never replace the actual spine/fragment passed to the reader. */
final class ContentsIndex {
    static final class Item {
        String title,fragment="";
        int spine=-1,depth,number;
        boolean group,open;
        Item parent;
        private String key;
    }

    private final List<Item> items;
    final boolean grouped;

    ContentsIndex(List<Item> items,Item selected) {
        this.items=items;
        ArrayDeque<Item> path=new ArrayDeque<>();
        int number=0;
        boolean groups=false;
        for(Item item:items) {
            while(!path.isEmpty() && path.peek().depth>=item.depth) path.pop();
            item.parent=path.peek();
            if(item.parent!=null) {
                item.parent.group=true;
                groups=true;
            }
            if(item.spine>=0) item.number=++number;
            path.push(item);
        }
        grouped=groups;
        reveal(selected);
    }

    void reveal(Item current) {
        for(Item p=current.parent;p!=null;p=p.parent) p.open=true;
    }

    boolean allOpen() {
        for(Item item:items) if(item.group && !item.open) return false;
        return true;
    }

    void expand(boolean open) {
        for(Item item:items) if(item.group) item.open=open;
    }

    private static String key(String value) {
        StringBuilder s=new StringBuilder(value.length());
        for(int i=0;i<value.length();i++) {
            char c=value.charAt(i);
            if(Character.isSpaceChar(c)||Character.isWhitespace(c)) continue;
            if(c>='０'&&c<='９') c=(char)('0'+c-'０');
            s.append(c);
        }
        return s.toString().toLowerCase(Locale.ROOT);
    }

    // Called serially on the reader worker. A matching volume includes its descendants.
    BitSet match(String query) {
        String term=key(query);
        boolean numeric=!term.isEmpty() && term.matches("[0-9]+");
        int wanted=0;
        if(numeric) {
            try { wanted=Integer.parseInt(term); }
            catch(NumberFormatException overflow) { return new BitSet(); }
        }
        BitSet matches=new BitSet(items.size());
        int volumeDepth=-1;
        for(int i=0;i<items.size();i++) {
            if(Thread.currentThread().isInterrupted()) return null;
            Item item=items.get(i);
            if(numeric) {
                if(wanted>0 && item.number==wanted) { matches.set(i); break; }
                continue;
            }
            if(volumeDepth>=item.depth) volumeDepth=-1;
            if(!term.isEmpty() && volumeDepth<0) {
                if(item.key==null) item.key=key(item.title);
                if(!item.key.contains(term)) continue;
                if(item.group) volumeDepth=item.depth;
            }
            if(item.spine>=0) matches.set(i);
        }
        return matches;
    }

    void project(List<Item> visible,BitSet matches,IntPredicate allowed) {
        visible.clear();
        int collapsed=-1;
        for(int i=0;i<items.size();i++) {
            Item item=items.get(i);
            if(matches!=null || allowed!=null) {
                if(item.spine<0 || (matches!=null && !matches.get(i))) continue;
                if(allowed==null || allowed.test(item.spine)) visible.add(item);
                continue;
            }
            if(collapsed>=0 && item.depth>collapsed) continue;
            visible.add(item);
            collapsed=item.group && !item.open ? item.depth : -1;
        }
    }
}
