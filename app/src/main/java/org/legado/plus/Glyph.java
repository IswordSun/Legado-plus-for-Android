package org.legado.plus;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Path;
import android.graphics.drawable.ShapeDrawable;
import android.graphics.drawable.shapes.PathShape;
import android.graphics.drawable.Drawable;
import android.view.View;

final class Glyph extends View {
    private final Drawable icon;
    private final int size;

    Glyph(Context context,String name,int color,int dp) {
        super(context);
        size=Math.round(dp*context.getResources().getDisplayMetrics().density);
        icon=context.getDrawable(shape(name)).mutate();
        icon.setTint(color);
    }

    @Override protected void onDraw(Canvas canvas) {
        int e=Math.min(size,Math.min(getWidth(),getHeight()));
        int x=(getWidth()-e)/2, y=(getHeight()-e)/2;
        icon.setBounds(x,y,x+e,y+e);
        icon.draw(canvas);
    }

    static Drawable pin(int color,int size) {
        Path path=new Path();
        path.moveTo(7,2);
        path.lineTo(17,2);
        path.quadTo(19,3,16,5);
        path.lineTo(16,11);
        path.lineTo(19,14);
        path.quadTo(20,16,18,16);
        path.lineTo(13,16);
        path.lineTo(12,23);
        path.lineTo(11,16);
        path.lineTo(6,16);
        path.quadTo(4,16,5,14);
        path.lineTo(8,11);
        path.lineTo(8,5);
        path.quadTo(5,3,7,2);
        path.close();
        Matrix angle=new Matrix();
        angle.setRotate(35,12,12);
        path.transform(angle);
        ShapeDrawable pin=new ShapeDrawable(new PathShape(path,24,24));
        pin.getPaint().setColor(color);
        pin.getPaint().setAntiAlias(true);
        pin.setBounds(0,0,size,size);
        return pin;
    }

    private static int shape(String name) {
        switch(name) {
            case "书架": return R.drawable.ic_shelf;
            case "发现": return R.drawable.ic_discover;
            case "Kindle": return R.drawable.ic_kindle;
            case "我的": return R.drawable.ic_mine;
            case "plus": return R.drawable.ic_plus;
            case "refresh": return R.drawable.ic_refresh;
            case "search": return R.drawable.ic_search;
            case "rows": return R.drawable.ic_rows;
            case "grid": return R.drawable.ic_grid;
            case "sort": return R.drawable.ic_sort;
            case "filter": return R.drawable.ic_filter;
            case "back": return R.drawable.ic_back;
            case "next": return R.drawable.ic_next;
            case "go": return R.drawable.ic_go;
            case "file": return R.drawable.ic_file;
            case "wifi": return R.drawable.ic_wifi;
            case "scan": return R.drawable.ic_scan;
            case "read": return R.drawable.ic_read;
            case "tune": return R.drawable.ic_tune;
            case "typography": return R.drawable.ic_reader_typography;
            case "info": return R.drawable.ic_info;
            default: throw new IllegalArgumentException(name);
        }
    }
}
