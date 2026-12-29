// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.view.View;

/** White balance is local to the reader, independent of the app palette. */
final class ReaderDisplay {
    static final String ENABLED="warm", LEVEL="warmth";
    static int level(SharedPreferences settings) {
        return Math.max(0,Math.min(100,settings.getInt(LEVEL,50)));
    }
    static void apply(View view,int level) {
        if(level==0) {
            view.setLayerType(View.LAYER_TYPE_NONE,null);
            return;
        }
        // Relative warmth, not a calibrated Kelvin value. Preserve black and alpha.
        float t=level/100f;
        Paint paint=new Paint();
        paint.setColorFilter(new ColorMatrixColorFilter(new float[]{
                1,0,0,0,0,
                0,1-.16f*t,0,0,0,
                0,0,1-.48f*t,0,0,
                0,0,0,1,0
        }));
        if(view.getLayerType()==View.LAYER_TYPE_HARDWARE) view.setLayerPaint(paint);
        else view.setLayerType(View.LAYER_TYPE_HARDWARE,paint);
    }
    static void show(Dialog dialog) {
        dialog.show();
        // The typography dialog also opens from the profile outside the reader.
        android.content.Context context=dialog.getContext();
        while(context instanceof android.content.ContextWrapper wrapper) {
            if(context instanceof BookActivity) {
                SharedPreferences prefs=context.getSharedPreferences("reader-device",0);
                if(prefs.getBoolean(ENABLED,false)) apply(dialog.getWindow().getDecorView(),level(prefs));
                return;
            }
            context=wrapper.getBaseContext();
        }
    }
}
