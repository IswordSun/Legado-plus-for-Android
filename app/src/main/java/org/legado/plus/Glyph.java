package org.legado.plus;

import android.content.Context;
import android.graphics.Canvas;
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

    private static int shape(String name) {
        switch(name) {
            case "书架": return R.drawable.ic_shelf;
            case "发现": return R.drawable.ic_discover;
            case "Kindle": return R.drawable.ic_kindle;
            case "我的": return R.drawable.ic_mine;
            case "plus": return R.drawable.ic_plus;
            case "search": return R.drawable.ic_search;
            case "rows": return R.drawable.ic_rows;
            case "grid": return R.drawable.ic_grid;
            case "sort": return R.drawable.ic_sort;
            case "back": return R.drawable.ic_back;
            case "next": return R.drawable.ic_next;
            case "go": return R.drawable.ic_go;
            case "file": return R.drawable.ic_file;
            case "scan": return R.drawable.ic_scan;
            case "read": return R.drawable.ic_read;
            case "tune": return R.drawable.ic_tune;
            case "info": return R.drawable.ic_info;
            default: throw new IllegalArgumentException(name);
        }
    }
}
