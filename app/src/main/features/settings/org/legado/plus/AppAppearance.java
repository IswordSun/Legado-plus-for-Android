// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;

/** A local app preference. The resolved system mode is never persisted. */
record AppAppearance(Theme theme,Mode mode,boolean dark) {
    enum Mode {
        LIGHT("浅色"), DARK("深色"), SYSTEM("跟随系统");
        final String title;
        Mode(String title) {this.title=title;}
    }
    enum Theme {
        FOREST("森系",0xff135b4c,0xff91d9bd,0xfffcfbf7,0xff151d1b),
        SEA("海盐",0xff205f98,0xff91caff,0xfff7fafe,0xff141b24),
        AMBER("琥珀",0xff914719,0xffffba80,0xfffff9f1,0xff221b16),
        WISTERIA("紫藤",0xff70489a,0xffd2b0fa,0xfffbf8ff,0xff1e1924);
        final String title;
        final int day,night,lightPaper,darkPaper;
        Theme(String title,int day,int night,int lightPaper,int darkPaper) {
            this.title=title;
            this.day=day;
            this.night=night;
            this.lightPaper=lightPaper;
            this.darkPaper=darkPaper;
        }
    }
    static AppAppearance resolve(Context context,Theme theme,Mode mode) {
        int ui=context.getResources().getConfiguration().uiMode;
        return new AppAppearance(theme,mode,mode==Mode.DARK || mode==Mode.SYSTEM &&
                (ui&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES);
    }
    static AppAppearance load(Context context) {
        var prefs=context.getSharedPreferences("appearance",0);
        Theme theme=Theme.FOREST;
        Mode mode=Mode.SYSTEM;
        for(Theme t:Theme.values()) if(t.name().equals(prefs.getString("theme",""))) theme=t;
        for(Mode m:Mode.values()) if(m.name().equals(prefs.getString("mode",""))) mode=m;
        return resolve(context,theme,mode);
    }
    void save(Context context) {
        context.getSharedPreferences("appearance",0).edit()
                .putString("theme",theme.name()).putString("mode",mode.name()).apply();
    }
    int accent() {return dark?theme.night:theme.day;}
    int paper() {return dark?theme.darkPaper:theme.lightPaper;}
    boolean original() {return theme==Theme.FOREST && !dark;}
    int ink() {return original()?0xff192f29:mix(dark?0xffe2e6ea:0xff202128,accent(),.14f);}
    int soft() {return original()?0xffe8f0e9:mix(paper(),accent(),dark?.125f:.085f);}
    int card() {return dark?mix(paper(),Color.WHITE,.04f):Color.WHITE;}
    int secondary() {return original()?0xff63716c:mix(paper(),ink(),dark?.73f:.69f);}
    int selection() {return original()?0xffdcece2:mix(paper(),accent(),dark?.20f:.14f);}
    int dialogStyle() {return dark?android.R.style.Theme_Material_Dialog_NoActionBar:
            android.R.style.Theme_Material_Light_Dialog_NoActionBar;}
    static int mix(int a,int b,float t) {
        return Color.rgb(Math.round(Color.red(a)*(1-t)+Color.red(b)*t),
                Math.round(Color.green(a)*(1-t)+Color.green(b)*t),
                Math.round(Color.blue(a)*(1-t)+Color.blue(b)*t));
    }
}
