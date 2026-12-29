// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.*;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.webkit.WebViewCompat;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URL;

/** A login attempt is isolated until the reader explicitly keeps it. */
public final class SourceLoginActivity extends Page {
    private WebView web;
    private String owner,address,profile;
    private SourceRule rule;
    private TextView done,status;
    private boolean ready;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout root=root(),bar=row(),titles=column();
        bar.setPadding(dp(12),dp(8),dp(12),dp(8));
        bar.addView(button("取消",false,this::finish));
        gap(bar,12);
        add(bar,titles,0,AUTO,1);
        gap(bar,8);
        done=button("完成",true,this::keep);
        enable(false);
        bar.addView(done);
        root.addView(bar);
        status=label("正在打开登录页…",13,SUB,false);
        status.setPadding(dp(16),0,dp(16),dp(10));
        root.addView(status);
        rule(root);
        try {
            owner=getIntent().getStringExtra("account");
            rule=Sources.load(this).rules.get(getIntent().getStringExtra("url"));
            if(rule==null || !rule.item.enabled || !DavAccount.get(this).id.equals(owner)
                    || !rule.version.equals(getIntent().getStringExtra("version"))) {
                status.setText("书源或账号已变化，请重新打开");
                return;
            }
            address=SourceSessions.address(this,rule);
            URL url=new URL(address);
            titles.addView(line(rule.item.name,16,INK,true));
            titles.addView(label(url.getAuthority(),13,GREEN,false));
            if(!SourceSessions.supported()) {
                status.setText("本机登录需要 Android 9 或更高版本和支持独立会话的系统 WebView。请更新后重试。");
                return;
            }
            new Thread(()->{
                try {
                    OnlineRequest.destination(this,url);
                    runOnUiThread(()->open(root));
                } catch(IOException invalid) {
                    runOnUiThread(()->status.setText("无法访问书源登录页，请检查地址和网络"));
                }
            },"source-login-address").start();
        } catch(IOException | RuntimeException failure) { status.setText("登录页不可用，请检查书源网址和系统 WebView"); }
    }
    @Override protected void onRestart() {
        super.onRestart();
        if(rule!=null && !SourceSessions.current(this,owner,rule.item.url,rule.version)) {
            enable(false);
            message("书源或账号已变化，请重新登录");
            finish();
        }
    }
    private void enable(boolean value) {
        ready=value;
        done.setEnabled(value);
        done.setAlpha(value?1f:.5f);
    }
    private boolean sameSite(String link) {
        try { return link!=null && OnlineRequest.sameOrigin(address,link); }
        catch(IOException bad) { return false; }
    }
    private void open(LinearLayout root) {
        if(isFinishing() || isDestroyed()) return;
        try {
            profile=SourceSessions.newProfile(this);
            web=new WebView(this);
            WebViewCompat.setProfile(web,profile);
            web.setSaveEnabled(false);
            web.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            WebSettings settings=web.getSettings();
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            WebViewCompat.getProfile(web).getCookieManager().setAcceptThirdPartyCookies(web,false);
            web.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest request) {
                    if(sameSite(request.getUrl().toString())) return false;
                    if(request.isForMainFrame()) status.setText("此书源需要跨站授权，暂不支持");
                    return true;
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req) {
                    String link=req.getUrl().toString();
                    try {
                        if(!req.isForMainFrame() || sameSite(link)) {
                            OnlineRequest.destination(getApplicationContext(),new URL(link));
                            return null;
                        }
                    } catch(IOException ignored) {}
                    return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));
                }
                @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon) {
                    enable(false);
                    if(!sameSite(url)) { v.stopLoading(); status.setText("此书源需要跨站授权，暂不支持"); }
                }
                @Override public void onPageCommitVisible(WebView v,String url) {
                    if(!sameSite(url)) return;
                    enable(true);
                    status.setText("请核对网址，登录成功后点「完成」。登录状态仅保存在本机。");
                }
                @Override public void onReceivedError(WebView v,WebResourceRequest req,WebResourceError error) {
                    if(req.isForMainFrame()) { enable(false); status.setText("无法打开登录页，请检查网络和书源地址"); }
                }
                @Override public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail) {
                    message("登录页已关闭，请重新登录");
                    release();
                    finish();
                    return true;
                }
            });
            add(root,web,FULL,0,1);
            web.loadUrl(address);
        } catch(RuntimeException unavailable) {
            release();
            status.setText("无法启动独立登录页，请更新系统 WebView 后重试");
        }
    }
    private void keep() {
        if(!ready || web==null || !sameSite(web.getUrl())) return;
        CookieManager cookies=WebViewCompat.getProfile(web).getCookieManager();
        if(android.text.TextUtils.isEmpty(cookies.getCookie(web.getUrl())) &&
                android.text.TextUtils.isEmpty(cookies.getCookie(rule.item.url))) {
            status.setText("未检测到可用的登录会话，请先完成网页登录");
            return;
        }
        enable(false);
        new Thread(()->{
            try { cookies.flush(); }
            catch(RuntimeException failed) {
                runOnUiThread(()->{
                    if(isFinishing() || isDestroyed()) return;
                    status.setText("未能保存登录状态，请重试");
                    enable(true);
                });
                return;
            }
            runOnUiThread(()->{
                if(isFinishing() || isDestroyed()) return;
                try {
                    SourceSessions.save(this,owner,rule,profile);
                    profile=null;
                    setResult(RESULT_OK);
                    message("已在本机保存登录状态");
                } catch(IOException stale) { message("书源或账号已变化，请重新登录"); }
                finish();
            });
        },"source-login-save").start();
    }
    @Override public void onBackPressed() {
        if(web!=null && web.canGoBack()) web.goBack(); else finish();
    }
    private void release() {
        if(web!=null) {
            if(web.getParent() instanceof ViewGroup parent) parent.removeView(web);
            web.destroy();
            web=null;
        }
        SourceSessions.discard(profile);
        profile=null;
    }
    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
