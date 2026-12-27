package org.legado.companion;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.net.URI;

/** Website-only sign-in. No pairing details, script bridge, page extraction or login verdict. */
public final class LoginActivity extends Activity {
    private static final int GREEN=0xff145640, PAPER=0xfffafaf6;
    private static String pending; // one use, not retained in saved state or the activity Intent
    private WebView web;
    private TextView status;

    static void launch(Activity from,String host,String url) {
        pending=Browser.webTarget(Pairing.checkTarget(url,host,Browser.LAB));
        try {
            from.startActivity(new Intent(from,LoginActivity.class));
        } catch (RuntimeException failed) {
            pending=null;
            throw failed;
        }
    }

    private int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String target=pending;
        pending=null;
        if (target==null || state!=null) { finish(); return; }
        String authority=URI.create(target).getRawAuthority();
        if (!Pairing.sameLoginSite(target,authority)) { finish(); return; }
        if (!Browser.LAB) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);

        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(PAPER);
        page.setOnApplyWindowInsetsListener((v,i)->{
            v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());
            return i;
        });
        LinearLayout bar=new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16),dp(6),dp(8),0);
        TextView site=new TextView(this);
        site.setTextDirection(View.TEXT_DIRECTION_LTR);
        site.setText(authority);
        site.setTextColor(GREEN);
        site.setTextSize(16);
        site.setTypeface(Typeface.DEFAULT_BOLD);
        bar.addView(site,new LinearLayout.LayoutParams(0,-2,1));
        Button close=new Button(this);
        close.setText("返回助手");
        close.setTextColor(GREEN);
        close.setFilterTouchesWhenObscured(true);
        close.setOnClickListener(v -> finish());
        bar.addView(close,-2,-2);
        page.addView(bar,-1,-2);
        status=new TextView(this);
        status.setTextColor(0xff53665d);
        status.setTextSize(14);
        status.setPadding(dp(16),dp(4),dp(16),dp(12));
        status.setText("请核对域名。完成授权后，返回助手通知 Kindle 检查。");
        page.addView(status,-1,-2);
        setContentView(page);

        try {
            web=new WebView(this);
            web.setSaveEnabled(false);
            web.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            WebSettings settings=web.getSettings();
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            settings.setSupportMultipleWindows(true); // no WebChromeClient accepts pop-ups
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            CookieManager.getInstance().setAcceptThirdPartyCookies(web,false);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest req) {
                    boolean blocked=!Pairing.sameLoginSite(req.getUrl().toString(),authority);
                    if (blocked && req.isForMainFrame()) warn("此页面需要跳转到其他网站。");
                    return blocked;
                }

                @Override public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest req) {
                    if (Pairing.sameLoginSite(req.getUrl().toString(),authority)) return null;
                    return new WebResourceResponse("text/plain","UTF-8",403,"Blocked",null,
                            new ByteArrayInputStream(new byte[0]));
                }

                @Override public void onPageStarted(WebView view,String url,Bitmap icon) {
                    if (!Pairing.sameLoginSite(url,authority)) {
                        view.stopLoading();
                        view.setVisibility(View.GONE);
                        warn("已停止打开未经核对的网站。");
                    }
                }

                @Override public void onReceivedError(WebView view,WebResourceRequest req,WebResourceError error) {
                    if (req.isForMainFrame()) warn("登录网页未能加载。");
                }

                @Override public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail) {
                    page.removeView(view);
                    view.destroy();
                    web=null;
                    warn("网页组件已停止。");
                    return true;
                }
            });
            page.addView(web,new LinearLayout.LayoutParams(-1,0,1));
            web.loadUrl(target);
        } catch (RuntimeException unavailable) {
            warn("系统网页组件不可用。");
        }
    }

    private void warn(String reason) {
        status.setTextColor(0xff973810);
        status.setText(reason + (Browser.LAB ? "请返回助手。" : "请返回助手，改用系统浏览器。"));
    }

    @Override protected void onPause() {
        if (web!=null) web.onPause();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (web!=null) web.onResume();
    }

    @Override protected void onDestroy() {
        if (web!=null) {
            if (web.getParent()!=null) ((LinearLayout)web.getParent()).removeView(web);
            web.destroy();
            web=null;
        }
        super.onDestroy();
    }
}
