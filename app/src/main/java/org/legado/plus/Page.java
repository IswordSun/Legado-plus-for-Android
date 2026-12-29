package org.legado.plus;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

abstract class Page extends Activity {
    private static final int RESUME_SOURCE=731;
    private SourceSessions.LoginRequired requested;
    private java.util.function.Consumer<Boolean> continuation;
    private Integer loginResult;
    interface LoginAction {
        void resume(Page host,SourceSessions.LoginRequired login,boolean success);
    }
    private record Pending(SourceSessions.LoginRequired login,LoginAction action) {}
    private static final LoginSlot<Pending> pending=new LoginSlot<>("readerLogin");
    private Pending handoff;

    @Override protected void onCreate(Bundle saved) {
        appearance=AppAppearance.load(this);
        applyPalette(appearance);
        setTheme(appearance.dark()?R.style.PlusDarkTheme:R.style.PlusTheme);
        super.onCreate(saved);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(PAPER));
        if(Build.VERSION.SDK_INT<35) {
            getWindow().setStatusBarColor(PAPER);
            getWindow().setNavigationBarColor(PAPER);
        }
        Pending previous=pending.take(saved);
        if(previous==null) return;
        if(!previous.login.current(this)) { message("书源或账号已变化，请重试"); return; }
        handoff=previous;
        awaitLogin(previous.login,ok->previous.action.resume(this,previous.login,ok));
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        if(handoff!=null) pending.save(out,handoff);
        super.onSaveInstanceState(out);
    }
    LoginAction loginAction() { return handoff==null?null:handoff.action; }

    boolean loginThen(SourceSessions.LoginRequired login,java.util.function.Consumer<Boolean> next) {
        return loginThen(login,next,null);
    }
    boolean loginThen(SourceSessions.LoginRequired login,java.util.function.Consumer<Boolean> next,LoginAction recovery) {
        if(requested!=null || isFinishing() || isDestroyed()) return false;
        if(!login.current(this)) { message("书源或账号已变化，请重试"); return false; }
        if(recovery!=null) handoff=new Pending(login,recovery);
        awaitLogin(login,next);
        startActivityForResult(new Intent(this,SourceLoginActivity.class)
                .putExtra("url",login.url).putExtra("account",login.owner)
                .putExtra("version",login.version),RESUME_SOURCE);
        return true;
    }
    // Recreated callers reattach to the existing system result without opening another WebView.
    void awaitLogin(SourceSessions.LoginRequired login,java.util.function.Consumer<Boolean> next) {
        requested=login;
        continuation=next;
    }
    boolean awaiting(SourceSessions.LoginRequired login) { return requested==login; }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==RESUME_SOURCE && requested!=null) loginResult=result;
    }
    @Override protected void onPostResume() {
        super.onPostResume();
        if(loginResult==null) return;
        var login=requested;
        var next=continuation;
        boolean ok=loginResult==RESULT_OK;
        if(handoff!=null && pending.peek()==handoff) pending.clear();
        handoff=null;
        loginResult=null;
        requested=null;
        continuation=null;
        if(isFinishing() || isDestroyed()) return;
        if(login.current(this)) next.accept(ok);
        else message("书源或账号已变化，请重试");
    }

    // All native screens in this process share one palette. Resolve it on
    // the UI thread before constructing any views, also on uiMode changes.
    AppAppearance appearance;
    static int PAPER, INK, GREEN, SUB, SOFT, LINE, ORANGE, WHITE, ERROR, SELECTED;
    static boolean night;
    static int dialogTheme;
    private static void applyPalette(AppAppearance a) {
        PAPER=a.paper();
        INK=a.ink();
        GREEN=a.accent();
        SUB=a.secondary();
        SOFT=a.soft();
        WHITE=a.card();
        SELECTED=a.selection();
        night=a.dark();
        LINE=a.original()?0xffe6e7df:AppAppearance.mix(PAPER,INK,night?.18f:.11f);
        ORANGE=night?0xffffb179:0xffdc7135;
        ERROR=night?0xffffa18b:0xffa43d27;
        dialogTheme=a.dialogStyle();
    }
    @Override protected void onResume() {
        super.onResume();
        if(!appearance.equals(AppAppearance.load(this)) && !isFinishing()) recreate();
    }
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
        view.setForeground(new RippleDrawable(ColorStateList.valueOf((GREEN&0xffffff)|0x20000000),null,fill(0xffffffff,14)));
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
