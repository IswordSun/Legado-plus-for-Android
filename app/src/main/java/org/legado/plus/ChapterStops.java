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
    private record Target(int order,String label) {}
    private final Map<Integer,Map<String,Target>> names=new HashMap<>();
    private final int[] counts;

    ChapterStops(int linearCount,JSONArray nav,IntUnaryOperator logical) {
        counts=new int[linearCount];
        Arrays.fill(counts,1);
        for(int i=0;nav!=null && i<nav.length();i++) {
            JSONObject row=nav.optJSONObject(i);
            if(row==null) continue;
            int spine=row.optInt("spine",row.optInt("chapter",-1));
            int index=spine<0?-1:logical.applyAsInt(spine);
            if(index<0 || index>=linearCount) continue;
            String id=row.isNull("fragment")?"":row.optString("fragment");
            if(id.startsWith("#")) id=id.substring(1);
            Map<String,Target> group=names.computeIfAbsent(index,key->new HashMap<>());
            String title=row.optString("title",row.optString("name","")).trim();
            group.putIfAbsent(id,new Target(i,title));
            counts[index]=group.size();
        }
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
                offsets.merge(offset,target,(a,b)->a.order<=b.order?a:b);
        }
        if(offsets.isEmpty()) return Ranges.SINGLE;
        return new Ranges(offsets.keySet().stream().mapToInt(Integer::intValue).toArray(),
                offsets.values().stream().map(Target::label).toArray(String[]::new));
    }

    Section resolve(int chapter,TxtPosition p,JSONObject data) {
        Ranges ranges=ranges(chapter,p,data);
        if(chapter>=0 && chapter<counts.length) counts[chapter]=ranges.points.length;
        return new Section(ranges,1+countBefore(chapter),countBefore(counts.length));
    }

    int countBefore(int chapter) {
        int count=0;
        for(int i=0;i<chapter && i<counts.length;i++) count+=counts[i];
        return count;
    }

    static class Ranges {
        static final Ranges SINGLE=new Ranges(new int[]{0},null);
        final int[] points;
        final String[] labels;
        private Ranges(int[] points,String[] labels) {
            this.points=points;this.labels=labels;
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
            return new Ranges(bytes,labels);
        }
        int last() {return points[points.length-1];}
        int next(int slot) {return slot+1<points.length?points[slot+1]:-1;}
    }
    static final class Section extends Ranges {
        final int first,total;
        private Section(Ranges ranges,int first,int total) {
            super(ranges.points,ranges.labels);
            this.first=first;this.total=total;
        }
    }
}
