// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntUnaryOperator;
import org.json.JSONArray;
import org.json.JSONObject;

/** A spine is the storage unit. MOBI often puts several TOC chapters in one spine. */
final class ChapterStops {
    private record Target(int order,String label,int number) {
        static Target preferred(Target a,Target b) {
            if((a.number>0)!=(b.number>0)) return a.number>0?a:b;
            return a.order<=b.order?a:b;
        }
    }
    private final Map<Integer,Map<String,Target>> names=new HashMap<>();
    private final int[] counts;
    // Display ordinals are independent of the spine keys used for annotations and sync.
    private final Target[] published;
    private final int publishedTotal;

    ChapterStops(int linearCount,JSONArray nav,IntUnaryOperator logical) {
        counts=new int[linearCount];
        Arrays.fill(counts,1);
        Target[] entries=new Target[linearCount];
        int total=0;
        boolean valid=true;
        for(int i=0;nav!=null && i<nav.length();i++) {
            JSONObject row=nav.optJSONObject(i);
            if(row==null) {valid=false;continue;}
            int number=row.optInt("chapterNumber",-1);
            int spine=row.optInt("spine",row.optInt("chapter",-1));
            int index=spine<0?-1:logical.applyAsInt(spine);
            if(number<0 || number>0 && (number!=total+1 || index<0 || index>=linearCount)) valid=false;
            if(number>0) total++;
            if(index<0 || index>=linearCount) continue;
            String id=row.isNull("fragment")?"":row.optString("fragment");
            if(id.startsWith("#")) id=id.substring(1);
            Map<String,Target> group=names.computeIfAbsent(index,key->new HashMap<>());
            String title=row.optString("title",row.optString("name","")).trim();
            Target target=new Target(i,title,number);
            entries[index]=target;
            group.merge(id,target,Target::preferred);
            counts[index]=group.size();
        }
        // Content before the first TOC entry has no number. Continuation files
        // inherit the last entry of the preceding file, as in Kindle toc_selected.
        for(int i=1;i<entries.length;i++) if(entries[i]==null) entries[i]=entries[i-1];
        published=valid && total>0?entries:null;
        publishedTotal=total;
    }

    boolean shared(int chapter) {
        var group=names.get(chapter);
        return group!=null && group.size()>1;
    }

    boolean complete(int chapter,Ranges ranges) {
        var group=names.get(chapter);
        return group!=null && ranges.labels!=null && ranges.points.length==group.size();
    }

    // The search worker shares the immutable TOC, never the reader's running counts.
    Ranges ranges(int chapter,TxtPosition p,JSONObject data) {
        Map<String,Target> fragments=names.get(chapter);
        if(fragments==null && published!=null && chapter>=0 && chapter<published.length) {
            Target previous=published[chapter];
            if(previous!=null && previous.number>0)
                return new Ranges(new int[]{0},new String[]{previous.label},new int[]{previous.number});
        }
        if(fragments==null || fragments.size()<2 || data==null) return Ranges.SINGLE;
        TreeMap<Integer,Target> offsets=new TreeMap<>();
        if(fragments.containsKey("")) offsets.put(0,fragments.get(""));
        JSONArray anchors=data.optJSONArray("anchors");
        for(int i=0;anchors!=null && i<anchors.length();i++) {
            JSONObject anchor=anchors.optJSONObject(i);
            if(anchor==null) continue;
            Target target=fragments.get(anchor.optString("id"));
            if(target==null) continue;
            int offset=p.offset(anchor.optInt("start",-1));
            // Match the directory's first entry when aliases share an anchor.
            if(offset>=0 && offset<p.body.length())
                offsets.merge(offset,target,Target::preferred);
        }
        if(offsets.isEmpty()) return Ranges.SINGLE;
        return new Ranges(offsets.keySet().stream().mapToInt(Integer::intValue).toArray(),
                offsets.values().stream().map(Target::label).toArray(String[]::new),
                published==null?null:offsets.values().stream().mapToInt(Target::number).toArray());
    }

    Section resolve(int chapter,TxtPosition p,JSONObject data) {
        Ranges ranges=ranges(chapter,p,data);
        if(chapter>=0 && chapter<counts.length) counts[chapter]=ranges.points.length;
        return new Section(ranges,number(chapter,ranges,0),total());
    }

    int total() {return published==null?countBefore(counts.length):publishedTotal;}

    int directoryCount() {return published==null?0:publishedTotal;}

    record Span(int first,int limit) {}

    // Only the final TOC entry in a shared file can extend into another file.
    Span span(int chapter,int number) {
        int first=chapter,limit=chapter+1;
        if(published!=null && number>0 && chapter>=0 && chapter<published.length) {
            Target entry=published[chapter];
            if(entry!=null && entry.number==number) {
                while(first>0 && published[first-1]==entry) first--;
                while(limit<published.length && published[limit]==entry) limit++;
            }
        }
        return new Span(first,limit);
    }

    int number(int chapter,Ranges ranges,int slot) {
        if(published==null) return 1+countBefore(chapter)+slot;
        if(ranges.numbers!=null) return ranges.numbers[slot];
        if(chapter<0 || chapter>=published.length) return 0;
        var group=names.get(chapter);
        if(group!=null && group.size()==1) return group.values().iterator().next().number;
        return published[chapter]==null?0:published[chapter].number;
    }

    private int countBefore(int chapter) {
        int count=0;
        for(int i=0;i<chapter && i<counts.length;i++) count+=counts[i];
        return count;
    }

    static class Ranges {
        static final Ranges SINGLE=new Ranges(new int[]{0},null,null);
        final int[] points;
        final String[] labels;
        final int[] numbers;
        private Ranges(int[] points,String[] labels,int[] numbers) {
            this.points=points;this.labels=labels;this.numbers=numbers;
        }
        String label(int slot,String fallback) {
            return labels==null || labels[slot].isEmpty()?fallback:labels[slot];
        }
        int slot(int offset) {
            int index=Arrays.binarySearch(points,offset);
            return index>=0?index:Math.max(0,-index-2);
        }
        Ranges byteRanges(TxtPosition page) {
            if(labels==null) return SINGLE;
            int[] bytes=new int[points.length];
            for(int i=0;i<points.length;i++) bytes[i]=page.bytes(points[i]);
            return new Ranges(bytes,labels,numbers);
        }
        int last() {return points[points.length-1];}
        int next(int slot) {return slot+1<points.length?points[slot+1]:-1;}
    }
    static final class Section extends Ranges {
        final int first,total;
        private Section(Ranges ranges,int first,int total) {
            super(ranges.points,ranges.labels,ranges.numbers);
            this.first=first;this.total=total;
        }
        int number(int slot) {return numbers==null?first+slot:numbers[slot];}
        String progress(int slot) {
            int current=number(slot);
            return current>0?current+" / "+total+" 章":"";
        }
    }
}
