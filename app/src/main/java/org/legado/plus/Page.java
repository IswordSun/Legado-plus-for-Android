package org.legado.plus;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

abstract class Page extends Activity {
    static final int PAPER=0xfffcfbf7, INK=0xff192f29, GREEN=0xff135b4c,
            SUB=0xff63716c, SOFT=0xffe8f0e9, LINE=0xffe6e7df, ORANGE=0xffdc7135, WHITE=0xffffffff;
    static final int FULL=-1, AUTO=-2;
    int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    LinearLayout column() {
        LinearLayout view=new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    LinearLayout row() {
        LinearLayout view=new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    LinearLayout root() {
        LinearLayout view=column();
        view.setBackgroundColor(PAPER);
        if (Build.VERSION.SDK_INT>=30) getWindow().setDecorFitsSystemWindows(false);
        view.setOnApplyWindowInsetsListener((v,i)->{
            if (Build.VERSION.SDK_INT>=30) {
                android.graphics.Insets bars=i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);
            } else {
                v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),
                        i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());
            }
            return i;
        });
        setContentView(view);
        return view;
    }

    TextView label(String value,float size,int color,boolean bold) {
        TextView t=new TextView(this);
        t.setTextSize(size);
        t.setText(value);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setGravity(Gravity.CENTER_VERTICAL);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    TextView line(String value,float size,int color,boolean bold) {
        TextView t=label(value,size,color,bold);
        t.setSingleLine();
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    GradientDrawable fill(int color,float r) {
        GradientDrawable g=new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    void action(View view, String desc, Runnable fn) {
        if (desc!=null) view.setContentDescription(desc);
        view.setOnClickListener(v->fn.run());
        view.setForeground(new RippleDrawable(ColorStateList.valueOf(0x20115b42),null,fill(WHITE,14)));
    }

    TextView button(String title, boolean primary, Runnable fn) {
        TextView t=label(title,15,primary ? WHITE:GREEN,true);
        t.setGravity(Gravity.CENTER);
        t.setBackground(fill(primary ? GREEN:SOFT,15));
        t.setMinimumHeight(dp(48));
        t.setPadding(dp(12),dp(10),dp(12),dp(10));
        action(t,null,fn);
        return t;
    }

    void add(LinearLayout parent, View child, int width, int height, float weight) {
        parent.addView(child,new LinearLayout.LayoutParams(width,height,weight));
    }

    void gap(LinearLayout parent,int amount) {
        parent.addView(new android.widget.Space(this),dp(amount),dp(amount));
    }

    void rule(LinearLayout parent) {
        View v=new View(this);
        v.setBackgroundColor(LINE);
        parent.addView(v,FULL,Math.max(1,dp(.65f)));
    }

    View tool(LinearLayout parent,String icon,String title,Runnable fn) {
        View view=new Glyph(this,icon,INK,22);
        action(view,title,fn);
        parent.addView(view,dp(44),dp(48));
        return view;
    }

    void message(String s) { Toast.makeText(this,s,Toast.LENGTH_SHORT).show(); }
}
