// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.io.IOException;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pairing comes from the native engine. Page numbers are logical, link targets are physical spines. */
final class PageSpread {
    final int first,last,left,right;
    final boolean rtl;
    final int width,height;
    private final int pixelsX,pixelsY;
    final float fitScale;
    float[] hit;
    private final JSONArray hotspots;

    PageSpread(JSONObject doc,int requested,int count,int linear,int width,int height) throws IOException {
        first=doc.optInt("first",requested);
        last=doc.optInt("last",requested);
        rtl=doc.optBoolean("rtl");
        left=doc.optInt("left",rtl?last:first);
        right=doc.optInt("right",rtl?first:last);
        if(first<0 || first>requested || last<requested || last>=count || last-first>1 ||
                (first<linear && last>=linear) ||
                paired() && (Math.min(left,right)!=first || Math.max(left,right)!=last))
            throw new IOException("跨页索引无效");
        this.width=width;
        this.height=height;
        hotspots=doc.optJSONArray("hotspots");
        JSONArray images=doc.optJSONArray("images");
        JSONObject image=images==null?null:images.optJSONObject(0);
        if(image==null || image.optString("file").isEmpty()) throw new IOException("缺少页面图像");
        pixelsX=image.optInt("width");
        pixelsY=image.optInt("height");
        // The raster contains the white gutters. Narrow pages fill the
        // viewport height, so fitting their width keeps the top edge at zero.
        int content=doc.optInt("contentWidth");
        fitScale=content>0?Math.min(4f,pixelsX/(float)content):1f;
    }

    // The decoder reports fractions of the (possibly cropped) page. The
    // displayed bitmap also includes centered white gutters on two sides.
    void highlight(JSONObject doc,JSONArray coords) throws IOException {
        int w=doc.optInt("contentWidth"),h=doc.optInt("contentHeight");
        if(w<=0 || h<=0 || w>pixelsX || h>pixelsY || coords.length()%4!=0)
            throw new IOException("PDF 页面坐标无效");
        hit=new float[coords.length()];
        for(int i=0;i<hit.length;i++) {
            boolean x=(i&1)==0;
            int raster=x?pixelsX:pixelsY,content=x?w:h;
            float point=(raster-content)/2+content*(coords.optInt(i)/1000000f);
            hit[i]=point*(x?width:height-1)/raster;
        }
    }

    boolean paired() {return first!=last;}
    int adjacent(boolean forward) {return forward?last+1:first-1;}
    int pageAt(float x) {return !paired()?first:x<width/2f?left:right;}
    String label(int total) {
        return (paired()?(first+1)+"–"+(last+1):Integer.toString(first+1))+" / "+total;
    }

    // Match the fit and centering in ReaderImages.Picture, including any margins.
    JSONObject hit(float px,float py) {
        if(hotspots==null || pixelsX<=0 || pixelsY<=0 || !Float.isFinite(px) || !Float.isFinite(py)) return null;
        int available=Math.max(1,height-1);
        double scale=Math.min(width/(double)pixelsX,available/(double)pixelsY);
        int w=Math.max(1,(int)Math.round(pixelsX*scale)),h=Math.max(1,(int)Math.round(pixelsY*scale));
        int x=(int)Math.floor((px-(width-w)/2)*pixelsX/w);
        int y=(int)Math.floor((py-(available-h)/2)*pixelsY/h);
        if(x<0 || y<0 || x>=pixelsX || y>=pixelsY) return null;
        for(int i=0;i<Math.min(256,hotspots.length());i++) {
            JSONObject link=hotspots.optJSONObject(i);
            if(link==null) continue;
            int x0=link.optInt("x0",-1),y0=link.optInt("y0",-1);
            int x1=link.optInt("x1",-1),y1=link.optInt("y1",-1);
            if(x0>=0 && y0>=0 && x1<=pixelsX && y1<=pixelsY &&
                    x>=x0 && x<x1 && y>=y0 && y<y1 && contains(link,x*16.0+8,y*16.0+8)) return link;
        }
        return null;
    }

    // Kindle image maps use sixteenths of a pixel. Include the boundary of a polygon.
    private static boolean contains(JSONObject link,double x,double y) {
        String shape=link.optString("shape","");
        if(shape.isEmpty() || shape.equals("r")) return true;
        JSONArray points=link.optJSONArray("coords");
        if(points==null) return false;
        int n=points.length();
        if(shape.equals("c") && n==3) {
            double dx=x-points.optDouble(0),dy=y-points.optDouble(1),r=points.optDouble(2);
            return r>0 && dx*dx+dy*dy<=r*r;
        }
        if(!shape.equals("p") || n<6 || n>128 || n%2!=0) return false;
        boolean inside=false;
        for(int a=n-2,b=0;b<n;a=b,b+=2) {
            double ax=points.optDouble(a),ay=points.optDouble(a+1);
            double bx=points.optDouble(b),by=points.optDouble(b+1);
            double cross=(x-ax)*(by-ay)-(y-ay)*(bx-ax);
            if(!Double.isFinite(cross)) return false;
            if(cross==0 && x>=Math.min(ax,bx) && x<=Math.max(ax,bx) &&
                    y>=Math.min(ay,by) && y<=Math.max(ay,by)) return true;
            if((ay>y)!=(by>y) && (cross<0)==(by>ay)) inside=!inside;
        }
        return inside;
    }
}
