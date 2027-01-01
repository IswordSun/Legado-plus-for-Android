// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.IOException;
import java.util.BitSet;
import org.legado.plus.Books.Book;

/** One offline lookup per dialog. Keep only the most recently decoded spine. */
final class ProgressPreview {
    record Part(String title,String text,int fromByte,int toByte) {}
    record Page(TxtPosition position,ChapterStops.Ranges ranges,boolean known,BitSet gaps) {
        String opening(int offset) {
            if(!known || position==null || offset<0 || offset>=position.body.length()) return "";
            int next=ranges.next(ranges.slot(offset));
            int limit=next<0?position.body.length():next;
            int start=visibleStart(offset,limit);
            if(start>=limit || Character.isLowSurrogate(position.body.charAt(start))) return "";
            int gap=gaps.nextSetBit(start);
            if(gap>=0) limit=Math.min(limit,gap);
            int end=Math.min(start+360,limit);
            if(Character.isHighSurrogate(position.body.charAt(end-1))) end--;
            String text=position.body.substring(start,end);
            int image=text.indexOf('\ufffc');
            return image<0?text:text.substring(0,image);
        }

        private int visibleStart(int offset,int limit) {
            // Never move the real anchor. Only skip a leading note or image
            // for display, and never take text from the following chapter.
            int start=offset;
            while(start<limit) {
                start=gaps.nextClearBit(start);
                if(start>=limit) break;
                char ch=position.body.charAt(start);
                if(!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) break;
                start++;
            }
            return start;
        }

        private String sample(int offset,int limit) {
            int start=visibleStart(offset,limit);
            if(start>=limit) return "";
            String text=position.bookmarkQuote(position.bytes(start));
            int gap=gaps.nextSetBit(start);
            if(gap>=0) limit=Math.min(limit,gap);
            return text.substring(0,Math.min(text.length(),limit-start)).trim().replaceAll("\\s+"," ");
        }

        boolean visible(Marks.Entry mark) {
            if(position==null) return false;
            int start=position.offset(mark.start),end=position.offset(mark.end);
            if(start<0 || end<=start || end-start!=mark.quote.length() ||
                    !position.body.startsWith(mark.quote,start)) return false;
            int gap=gaps.nextSetBit(start);
            return gap<0 || gap>=end;
        }

        Part at(int offset,String fallback) {
            if(position==null) return new Part(fallback,"",-1,-1);
            int slot=ranges.slot(offset);
            int next=ranges.next(slot);
            String title=ReaderNotes.label(ranges.label(slot,fallback),fallback);
            String text=sample(offset,next<0?position.body.length():next);
            // Section boundaries are UTF-16 offsets. Marks use UTF-8 bytes.
            int from=known?(slot==0?0:position.bytes(ranges.points[slot])):-1;
            int to=next<0?Integer.MAX_VALUE:position.bytes(next);
            return new Part(title,text,from,to);
        }
    }

    private final Books store;
    private final Book book;
    private final ChapterStops stops;
    private int last=-1;
    private Page cached;

    ProgressPreview(Books store,Book book) {
        this.store=store;
        this.book=book;
        ChapterStops toc=null;
        if(book.rich && !book.allFixed()) {
            try { toc=new ChapterStops(book.linearCount,store.navigation(book),book::logical); }
            catch(IOException unavailable) { /* Still allow verified positions. */ }
        }
        stops=toc;
    }

    String chapterStatus(int offset) {
        boolean reading=book.lastOpened>0 || book.percent>0 || book.chapter>0;
        int current=book.chapter+1,total=book.count;
        if(stops!=null) {
            total=stops.total();
            if(reading && book.chapter>=book.linearCount) return "附页  ·  共 "+total+" 章";
            var ranges=ChapterStops.Ranges.SINGLE;
            if(reading && stops.shared(book.chapter)) {
                try {
                    Page page=load(book.chapter);
                    if(page.known()) ranges=page.ranges();
                    else reading=false;
                } catch(IOException unavailable) { reading=false; }
            }
            current=stops.number(book.chapter,ranges,ranges.slot(offset));
            if(current<=0) reading=false;
        }
        return (reading?"第 "+current+" 章  ·  ":"")+"共 "+total+" 章";
    }

    String opening(int index,int offset) throws IOException {
        if(index<0 || index>=book.linearCount || book.fixed(index)) return "";
        return opening(index,offset,store.openingPage(book,index));
    }

    String opening(int index,int offset,org.json.JSONObject doc) throws IOException {
        if(doc==null && (book.rich || book.online!=null)) return "";
        return describe(index,doc).opening(offset);
    }

    Page load(int index) throws IOException {
        if(index==last && cached!=null) return cached;
        cached=describe(index,book.fixed(index)?null:store.cachedPage(book,index));
        last=index;
        return cached;
    }

    private Page describe(int index,org.json.JSONObject doc) throws IOException {
        if(doc!=null) {
            String title=book.rich?"":store.chapters(book).get(index);
            var p=new TxtPosition(book.id,book.address(index),title,doc.optString("text"),book.rich,false);
            boolean shared=stops!=null && stops.shared(index);
            var ranges=stops==null?ChapterStops.Ranges.SINGLE:stops.ranges(index,p,doc);
            // Missing targets or aliases can hide a boundary. Avoid guessing
            // which marks belong here or comparing offsets in that case.
            boolean known=!book.rich || stops!=null && (!shared || stops.complete(index,ranges));
            return new Page(p,ranges,known,ReaderSlice.exclusions(p,doc));
        } else {
            TxtPosition p=book.fixed(index) || book.online!=null?null:store.position(book,index,false);
            return new Page(p,ChapterStops.Ranges.SINGLE,!book.rich || stops!=null,new BitSet());
        }
    }
}
