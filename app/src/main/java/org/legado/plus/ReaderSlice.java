// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import org.json.JSONArray;
import org.json.JSONObject;

/** Bounded display window. Navigation, selections and bookmarks retain full chapter coordinates. */
final class ReaderSlice {
    private static final int CHARS=24000, PICTURES=20;
    final String text;
    final int previous,next;
    private final int start;
    private final int[] hiddenStart,hiddenEnd,cut;

    ReaderSlice(TxtPosition p,JSONObject data,int at) {
        this(p,data,at,0,-1);
    }

    ReaderSlice(TxtPosition p,JSONObject data,int at,int begin,int end) {
        String body=p.body;
        ArrayList<int[]> ranges=new ArrayList<>();
        JSONArray hidden=data.optJSONArray("hidden");
        for(int i=0;hidden!=null && i<hidden.length();i++) {
            JSONObject r=hidden.optJSONObject(i);
            if(r==null) continue;
            int a=p.offset(r.optInt("start",-1)),b=p.offset(r.optInt("end",-1));
            if(a<0 || b<=a) continue;
            if(b<body.length() && body.charAt(b)=='\n' && (a==0 || body.charAt(a-1)=='\n')) b++;
            ranges.add(new int[]{a,b});
        }
        ranges.sort(Comparator.comparingInt(r->r[0]));
        int n=0;
        for(int[] r:ranges) {
            if(n>0 && r[0]<=ranges.get(n-1)[1]) {
                int[] prev=ranges.get(n-1);
                prev[1]=Math.max(prev[1],r[1]);
            } else ranges.set(n++,r);
        }
        hiddenStart=new int[n];
        hiddenEnd=new int[n];
        cut=new int[n];
        int removed=0;
        for(int i=0;i<n;i++) {
            int[] r=ranges.get(i);
            hiddenStart[i]=r[0];hiddenEnd[i]=r[1];
            cut[i]=r[0]-removed;
            removed+=r[1]-r[0];
        }
        int size=body.length()-removed;
        JSONArray images=data.optJSONArray("images");
        int[] positions=new int[images==null?0:images.length()];
        int used=0;
        for(int i=0;images!=null && i<images.length();i++) {
            JSONObject image=images.optJSONObject(i);
            if(image==null) continue;
            int src=p.offset(image.optInt("start",-1));
            if(src>=0 && unhide(visible(src))==src) positions[used++]=visible(src);
        }
        Arrays.sort(positions,0,used);
        int target=visible(Math.max(0,Math.min(at,body.length())));
        // Keep the raw spine for WebDAV and selection coordinates. Only bound
        // the display to section anchors that are safe paragraph boundaries.
        int prev=-1,left=visible(begin),right,k=0;
        if(end>0) size=visible(end);
        while(true) {
            right=Math.min(size,left+CHARS);
            while(k<used && positions[k]<left) k++;
            if(k+PICTURES<used && positions[k+PICTURES]>left)
                right=Math.min(right,positions[k+PICTURES]);
            if(right<size) {
                int floor=Math.max(left+(right-left)/2,right-4096);
                for(int j=right-1;j>=floor;j--) {
                    if(body.charAt(unhide(j))=='\n') {right=j+1;break;}
                }
                if(right>left+1 && Character.isLowSurrogate(body.charAt(unhide(right)))) right--;
            }
            if(right>=size || target<right) break;
            prev=left;
            left=right;
        }
        start=left;
        previous=prev<0?-1:unhide(prev);
        next=right>=size?-1:unhide(right);
        if(n==0) text=body.substring(left,right);
        else {
            StringBuilder result=new StringBuilder(right-left);
            for(int i=left;i<right;i++) result.append(body.charAt(unhide(i)));
            text=result.toString();
        }
    }

    private int visible(int raw) {
        int i=Arrays.binarySearch(hiddenStart,raw);
        if(i>=0) return cut[i];
        i=-i-2;
        return i<0?raw:cut[i]+Math.max(0,raw-hiddenEnd[i]);
    }

    private int unhide(int displayed) {
        int i=Arrays.binarySearch(cut,displayed);
        if(i<0) i=-i-2;
        return i<0?displayed:displayed-cut[i]+hiddenEnd[i];
    }

    int offset(int raw) { return Math.max(0,Math.min(text.length(),visible(raw)-start)); }
    int raw(int displayed) { return unhide(start+displayed); }
    int rawEnd(int exclusive) { return exclusive==0?raw(0):raw(exclusive-1)+1; }
    boolean contains(int raw) { return raw>=raw(0) && raw<=rawEnd(text.length()) && raw(offset(raw))==raw; }
}
