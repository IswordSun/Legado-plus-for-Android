// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntUnaryOperator;
import org.json.JSONArray;
import org.json.JSONObject;

/** A spine is the storage unit. MOBI often puts several TOC chapters in one spine. */
final class ChapterStops {
    private final Map<Integer,Set<String>> names=new HashMap<>();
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
            Set<String> group=names.computeIfAbsent(index,key->new HashSet<>());
            group.add(id);
            counts[index]=group.size();
        }
    }

    Section resolve(int chapter,TxtPosition p,JSONObject data) {
        int[] points={0};
        Set<String> fragments=names.get(chapter);
        if(fragments!=null && fragments.size()>1) {
            TreeSet<Integer> offsets=new TreeSet<>();
            if(fragments.contains("")) offsets.add(0);
            JSONArray anchors=data.optJSONArray("anchors");
            for(int i=0;anchors!=null && i<anchors.length();i++) {
                JSONObject anchor=anchors.optJSONObject(i);
                if(anchor==null || !fragments.contains(anchor.optString("id"))) continue;
                int offset=p.offset(anchor.optInt("start",-1));
                if(offset>=0 && offset<p.body.length()) offsets.add(offset);
            }
            if(!offsets.isEmpty()) points=offsets.stream().mapToInt(Integer::intValue).toArray();
            counts[chapter]=points.length;
        }
        int first=1,total=0;
        for(int i=0;i<counts.length;i++) {
            if(i<chapter) first+=counts[i];
            total+=counts[i];
        }
        return new Section(points,first,total);
    }

    static final class Section {
        final int[] points;
        final int first,total;
        private Section(int[] points,int first,int total) {
            this.points=points;this.first=first;this.total=total;
        }
        int slot(int offset) {
            int index=Arrays.binarySearch(points,offset);
            return index>=0?index:Math.max(0,-index-2);
        }
        int last() {return points[points.length-1];}
        int next(int slot) {return slot+1<points.length?points[slot+1]:-1;}
    }
}
