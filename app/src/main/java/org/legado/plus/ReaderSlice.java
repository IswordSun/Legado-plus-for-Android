// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Bounded display window. Navigation, selections and bookmarks retain full chapter coordinates. */
final class ReaderSlice {
    private static final int CHARS=24000, PICTURES=20;
    static final int COLUMN_CHARS=2048;
    record Window(int previous,int start,int limit,int following) {}
    final String text;
    final int previous,next;
    private final int start,sourceLength;
    private final BitSet blanks;
    private final BitSet excluded;
    // Only inserted runs need a map, not every UTF-16 code unit of a long chapter.
    record Illustration(int index,int position) {}
    record Insertion(int at,int before,int after) {}
    final ArrayList<Illustration> illustrations=new ArrayList<>();
    private final ArrayList<Insertion> inserted=new ArrayList<>();
    // One bit per hidden UTF-16 unit plus one prefix count per word.
    // A chapter of alternating text and empty lines must not allocate a
    // separate object (or Android span) for each removed paragraph.
    private final long[] hidden;
    private final int[] prefix;

    ReaderSlice(TxtPosition p,JSONObject data,int at) {
        this(p,data,at,0,-1,false);
    }

    ReaderSlice(TxtPosition p,JSONObject data,int at,boolean skipBlank) {
        this(p,data,at,0,-1,skipBlank);
    }

    ReaderSlice(TxtPosition p,JSONObject data,int at,int begin,int end) {
        this(p,data,at,begin,end,false);
    }

    ReaderSlice(TxtPosition p,JSONObject data,int at,int begin,int end,boolean skipBlank) {
        this(p,data,at,begin,end,skipBlank,null);
    }

    ReaderSlice(TxtPosition p,JSONObject data,int at,int begin,int end,boolean skipBlank,
                Window window) {
        if(window!=null) {
            begin=window.start();
            end=window.limit();
        }
        String body=p.body;
        sourceLength=body.length();
        BitSet cuts=hiddenText(p,data);
        JSONArray art=data.optJSONArray("illustrations");
        blanks=skipBlank && !data.optBoolean("fixed")?blankLines(p,art,cuts):null;
        excluded=excludeReplacements(p,data,(BitSet)cuts.clone());
        if(blanks!=null) cuts.or(blanks);
        hidden=cuts.toLongArray();
        prefix=new int[hidden.length+1];
        for(int i=0;i<hidden.length;i++) prefix[i+1]=prefix[i]+64-Long.bitCount(hidden[i]);
        int size=visible(body.length());
        JSONArray images=data.optJSONArray("images");
        int[] positions=new int[images==null?0:images.length()];
        int used=0;
        for(int i=0;images!=null && i<images.length();i++) {
            JSONObject image=images.optJSONObject(i);
            if(image==null || image.has("glyphEm")) continue;
            int src=p.offset(image.optInt("start",-1));
            if(src>=0 && unhide(visible(src))==src) positions[used++]=visible(src);
        }
        Arrays.sort(positions,0,used);
        int target=visible(Math.max(0,Math.min(at,body.length())));
        boolean vertical=RichPage.vertical(p,data,at);
        int capacity=vertical?COLUMN_CHARS:CHARS;
        // Keep the raw spine for WebDAV and selection coordinates. Only bound
        // the display to section anchors that are safe paragraph boundaries.
        int prev=-1,left=visible(begin),right,k=0;
        if(end>0) size=visible(end);
        while(true) {
            right=Math.min(size,left+capacity);
            while(k<used && positions[k]<left) k++;
            if(k+PICTURES<used && positions[k+PICTURES]>left)
                right=Math.min(right,positions[k+PICTURES]);
            if(right<size) {
                int floor=Math.max(left+(right-left)/2,right-4096);
                for(int j=right-1;j>=floor;j--) {
                    if(body.charAt(unhide(j))=='\n') {right=j+1;break;}
                }
                if(vertical && images!=null) {
                    // A 1em seal can represent a multi-character source range.
                    // Never split that replacement between consecutive windows.
                    int raw=unhide(right);
                    for(int i=0;i<images.length();i++) {
                        JSONObject row=images.optJSONObject(i);
                        if(row==null) continue;
                        int a=p.offset(row.optInt("start",-1)),b=p.offset(row.optInt("end",-1));
                        if(a<raw && raw<b && a>=0 && visible(a)>left) {right=visible(a);break;}
                    }
                }
                if(right>left+1 && Character.isLowSurrogate(body.charAt(unhide(right)))) right--;
            }
            if(right>=size || target<right) break;
            prev=left;
            left=right;
        }
        start=left;
        previous=prev>=0?unhide(prev):window==null?-1:window.previous();
        next=right<size?unhide(right):window==null?-1:window.following();
        String plain;
        if(hidden.length==0) plain=body.substring(left,right);
        else {
            StringBuilder result=new StringBuilder(right-left);
            int limit=unhide(right);
            for(int i=unhide(left);i<limit;) {
                int stop=cuts.nextSetBit(i);
                if(stop<0 || stop>limit) stop=limit;
                result.append(body,i,stop);
                i=cuts.nextClearBit(stop);
            }
            plain=result.toString();
        }
        text=illustrate(p,vertical?columnIndents(body,plain):plain,art);
    }

    // A legacy U+E5E5 pair at the beginning of a Chinese paragraph represents
    // two fullwidth spaces. Check the source across window edges and change
    // only the displayed cells, never the text used for bookmarks or sync.
    private String columnIndents(String body,String plain) {
        StringBuilder result=null;
        for(int i=plain.indexOf('\ue5e5');i>=0;i=plain.indexOf('\ue5e5',i+1)) {
            int first=unhide(start+i);
            if(first>0 && body.charAt(first-1)=='\ue5e5') first--;
            if((first>0 && body.charAt(first-1)!='\n') || first+2>=body.length() ||
                    body.charAt(first+1)!='\ue5e5') continue;
            int next=body.codePointAt(first+2);
            if(!(next>=0x3400 && next<=0x9fff || next>=0x20000 && next<=0x323af) &&
                    "「『（《〈【“‘([{".indexOf(next)<0) continue;
            if(result==null) result=new StringBuilder(plain);
            result.setCharAt(i,'\u3000');
        }
        return result==null?plain:result.toString();
    }

    private static BitSet blankLines(TxtPosition p,JSONArray art,BitSet cuts) {
        BitSet anchored=new BitSet(),blank=new BitSet();
        for(int i=0;art!=null && i<art.length();i++) {
            JSONObject row=art.optJSONObject(i);
            int at=row==null?-1:p.offset(row.optInt("offset",-1));
            if(at>=0) anchored.set(at);
        }
        String body=p.body;
        for(int a=0,b;a<body.length();a=b) {
            int newline=body.indexOf('\n',a);
            b=newline<0?body.length():newline+1;
            int i=a;
            while(i<b && !anchored.get(i)) {
                char c=body.charAt(i);
                if(!cuts.get(i) && !Character.isWhitespace(c) && !Character.isSpaceChar(c)) break;
                i++;
            }
            if(i==b) blank.set(a,b);
        }
        blank.andNot(cuts);
        return blank;
    }

    private int anchor(TxtPosition p,JSONObject row) {
        int raw=row==null?-1:p.offset(row.optInt("offset",-1));
        if(raw<0) return -1;
        int at=visible(raw);
        return unhide(at)==raw?at-start:-1;
    }

    private String illustrate(TxtPosition p,String plain,JSONArray rows) {
        if(rows==null || rows.length()==0) return plain;
        StringBuilder display=new StringBuilder();
        int last=0;
        for(int i=0;i<rows.length();) {
            JSONObject row=rows.optJSONObject(i);
            int at=anchor(p,row);
            if(at<last || at>plain.length() || at==plain.length() && next>=0) {i++;continue;}
            display.append(plain,last,at);
            int before=display.length();
            if(at>0 && plain.charAt(at-1)!='\n') display.append('\n');
            for(;;) {
                illustrations.add(new Illustration(i,display.length()));
                display.append('\ufffc');
                row=rows.optJSONObject(++i);
                if(anchor(p,row)!=at) break;
                display.append('\n');
            }
            if(at<plain.length() && plain.charAt(at)!='\n') display.append('\n');
            inserted.add(new Insertion(at,before,display.length()));
            last=at;
        }
        return display.append(plain,last,plain.length()).toString();
    }

    private int visible(int raw) {
        if(raw<=0 || hidden.length==0) return raw;
        int word=raw>>>6;
        if(word>=hidden.length) return raw-(hidden.length*64-prefix[hidden.length]);
        return prefix[word]+Long.bitCount(~hidden[word]&((1L<<(raw&63))-1));
    }

    private int unhide(int displayed) {
        if(displayed<0 || hidden.length==0) return displayed;
        if(displayed>=prefix[hidden.length]) return displayed+hidden.length*64-prefix[hidden.length];
        // Upper bound, not binarySearch: entire words may have been hidden.
        int lo=0,hi=hidden.length;
        while(lo+1<hi) {
            int mid=(lo+hi)>>>1;
            if(prefix[mid]<=displayed) lo=mid;
            else hi=mid;
        }
        int k=displayed-prefix[lo];
        if(hidden[lo]==0) return lo*64+k;
        long bits=~hidden[lo];
        while(k-->0) bits&=bits-1;
        return lo*64+Long.numberOfTrailingZeros(bits);
    }

    int offset(int raw) { return project(raw,true); }
    int endOffset(int raw) { return project(raw,false); }

    // At an insertion point a range ending here stops before the picture,
    // while a new range starts after it. No synthetic line is ever selected.
    private int project(int raw,boolean after) {
        int source=visible(raw)-start,display=source;
        for(Insertion run:inserted) {
            if(source<run.at || !after && source==run.at) break;
            display+=run.after-run.before;
        }
        return Math.max(0,Math.min(text.length(),display));
    }

    int raw(int displayed) {
        int source=displayed;
        for(Insertion run:inserted) {
            if(displayed<=run.before) break;
            if(displayed<=run.after) return unhide(start+run.at);
            source-=run.after-run.before;
        }
        return unhide(start+source);
    }
    int rawEnd(int exclusive) {
        if(exclusive==0) return raw(0);
        for(Insertion run:inserted) {
            if(exclusive<=run.before) break;
            if(exclusive<=run.after) return unhide(start+run.at);
        }
        return raw(exclusive-1)+1;
    }
    // An existing bookmark may point into a line folded by a later theme.
    // Project it for the toolbar only; the stored original anchor stays intact.
    int bookmark(int raw) {
        if(raw<0 || blanks==null || !blanks.get(raw)) return raw;
        int pos=visible(raw);
        int anchor=unhide(pos);
        return anchor==sourceLength && pos>0?unhide(pos-1):anchor;
    }

    boolean contains(int raw) { return raw>=raw(0) && raw<=rawEnd(text.length()) && raw(offset(raw))==raw; }

    private static BitSet hiddenText(TxtPosition p,JSONObject data) {
        String body=p.body;
        BitSet cuts=new BitSet();
        JSONArray notes=data.optJSONArray("hidden");
        for(int i=0;notes!=null && i<notes.length();i++) {
            JSONObject r=notes.optJSONObject(i);
            if(r==null) continue;
            int a=p.offset(r.optInt("start",-1)),b=p.offset(r.optInt("end",-1));
            if(a<0 || b<=a) continue;
            if(b<body.length() && body.charAt(b)=='\n' && (a==0 || body.charAt(a-1)=='\n')) b++;
            cuts.set(a,b);
        }
        return cuts;
    }

    // Folded blank lines and inserted illustrations still have continuous
    // source text. Note badges and picture placeholders replace source bytes.
    private static BitSet excludeReplacements(TxtPosition p,JSONObject data,BitSet bits) {
        exclude(p,bits,data.optJSONArray("notes"),true);
        exclude(p,bits,data.optJSONArray("images"),false);
        return bits;
    }

    private static void exclude(TxtPosition p,BitSet bits,JSONArray rows,boolean notes) {
        for(int i=0;rows!=null && i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);
            if(row==null || notes && row.optString("text","").isEmpty()) continue;
            int start=p.offset(row.optInt("start",-1)),end=p.offset(row.optInt("end",-1));
            if(start>=0 && end>start) bits.set(start,end);
        }
    }

    // Offline previews need the same source gaps, without laying out a page.
    static BitSet exclusions(TxtPosition p,JSONObject data) {
        return excludeReplacements(p,data,hiddenText(p,data));
    }

    int excerptEnd(ChapterStops.Ranges section,int from,int to) {
        int next=section.next(section.slot(from));
        int gap=excluded.nextSetBit(from);
        if(next>=0) to=Math.min(to,next);
        return gap<0?to:Math.min(to,gap);
    }

    record Excerpt(int start,int end) {}
    // One WebDAV annotation describes one contiguous original UTF-8 range.
    ArrayList<Excerpt> excerpts(TxtPosition page,ChapterStops.Ranges section,int from,int to) {
        ArrayList<Excerpt> result=new ArrayList<>();
        for(int a=excluded.nextClearBit(from);a<to;) {
            int stop=excerptEnd(section,a,to);
            int b=stop;
            if(a!=from || b!=to) {
                while(a<b && Character.isWhitespace(page.body.charAt(a))) a++;
                while(b>a && Character.isWhitespace(page.body.charAt(b-1))) b--;
            }
            if(b>a) result.add(new Excerpt(a,b));
            a=excluded.nextClearBit(stop);
        }
        return result;
    }

    record Passage(int base,String text,int seam,boolean forward) {}
    Passage passage(TxtPosition p,ChapterStops.Section section,int from,int to,boolean forward) {
        if(from<0 || to<=from || to>text.length() || (forward?next:previous)<0) return null;
        int fixed=forward?raw(from):rawEnd(to);
        int seam=forward?next:raw(0);
        int slot=section.slot(forward?fixed:fixed-1);
        int end=section.next(slot);
        int limit=forward?(end<0?p.body.length():end):section.points[slot];
        int step=forward?1:-1;
        if((limit-seam)*step<=0 || (seam-fixed)*step<=0 || p.bytes(fixed)<0) return null;
        // Scan at most the mark budget, even if a hidden range spans megabytes.
        int i=fixed;
        while(i!=limit) {
            int cp=forward?p.body.codePointAt(i):p.body.codePointBefore(i);
            int j=i+step*Character.charCount(cp);
            if((j-limit)*step>0 || excluded.get(Math.min(i,j)) || cp=='\ufffc' ||
                    Math.abs(p.bytes(j)-p.bytes(fixed))>Marks.QUOTE_BYTES) break;
            i=j;
        }
        if((i-seam)*step<=0) return null;
        int base=Math.min(i,fixed);
        return new Passage(base,p.body.substring(base,Math.max(i,fixed)),seam-base,forward);
    }
}
