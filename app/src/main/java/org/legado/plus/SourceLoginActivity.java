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
    private SourceForm form;
    private String owner,address,profile,prior;
    private WebAuthorization authorization;
    private TextView site;
    private LinearLayout container;
    private boolean routing,saving,stopped;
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
            titles.addView(line(rule.item.name,16,INK,true));
            TextView host=label("",13,GREEN,false);
            titles.addView(host);
            site=host;
            container=root;
            if(rule.formLogin()) {
                done.setVisibility(View.GONE);
                form=new SourceForm(this,root,status,host,rule,owner);
                return;
            }
            address=SourceSessions.address(this,rule);
            prior=SourceSessions.currentGrant(this,owner,rule);
            URL url=new URL(address);
            host.setText(url.getAuthority());
            if(!SourceSessions.supported()) {
                status.setText("本机登录需要 Android 9 或更高版本和支持独立会话的系统 WebView。请更新后重试。");
                return;
            }
            new Thread(()->{
                try {
                    OnlineRequest.destination(this,url);
                    WebAuthorization plan=rule.webAuthorization ?
                            new WebAuthorization(this,owner,rule) : null;
                    runOnUiThread(()->{
                        if(isFinishing() || isDestroyed()) return;
                        authorization=plan;
                        if(plan!=null) address=plan.start;
                        open(address);
                    });
                } catch(OnlineParser.Problem | org.json.JSONException invalid) {
                    runOnUiThread(()->status.setText("授权配置无效，请检查书源的授权站、回调和验证地址"));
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
    private void stopAttempt(String reason) {
        stopped=true;
        enable(false);
        status.setText(reason);
        if(web!=null) web.stopLoading();
    }
    private void route(WebView view,String from,WebResourceRequest request) {
        if(view!=web || routing || stopped || saving) return;
        if(authorization==null) {
            status.setText("书源未声明授权站点，请更新书源后重试");
            return;
        }
        if(!request.getMethod().equals("GET")) {
            stopAttempt("已阻止跨站提交，请取消后重新登录");
            return;
        }
        String link=request.getUrl().toString();
        routing=true;
        enable(false);
        status.setText("正在核对授权站点…");
        new Thread(()->{
            try {
                authorization.change(from,link);
                runOnUiThread(()->{
                    if(view!=web || stopped || isFinishing() || isDestroyed()) return;
                    destroyWindow();
                    if(authorization.returned()) authorization.discardProviders();
                    routing=false;
                    open(link);
                });
            } catch(Exception invalid) {
                runOnUiThread(()->{
                    if(web==view) stopAttempt("授权站点或回调验证失败，原登录状态未变");
                });
            }
        },"source-login-redirect").start();
    }

    private void open(String page) {
        if(isFinishing() || isDestroyed()) return;
        try {
            if(profile==null) profile=SourceSessions.newProfile(this);
            String selected=authorization==null ? profile : authorization.browser(page,profile);
            site.setText(new URL(page).getAuthority());
            status.setText(sameSite(page)?"正在打开书源登录页…":"请核对授权站网址，再继续登录");
            web=new WebView(this);
            WebViewCompat.setProfile(web,selected);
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
                    if(v!=web || stopped || routing || saving) return true;
                    String link=request.getUrl().toString();
                    try {
                        if(OnlineRequest.sameOrigin(page,link)) {
                            if(authorization!=null && request.isForMainFrame() && authorization.isCallback(link)) {
                                stopAttempt("回调来源不匹配，请取消后重新登录");
                                return true;
                            }
                            return false;
                        }
                    } catch(IOException invalid) { return true; }
                    if(request.isForMainFrame()) route(v,page,request);
                    return true;
                }
                @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req) {
                    String link=req.getUrl().toString();
                    try {
                        if(!req.isForMainFrame() || OnlineRequest.sameOrigin(page,link)) {
                            OnlineRequest.destination(getApplicationContext(),new URL(link));
                            return null;
                        }
                    } catch(IOException ignored) {}
                    return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));
                }
                @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon) {
                    if(v!=web || routing || stopped) return;
                    enable(false);
                    try {
                        if(!saving && OnlineRequest.sameOrigin(page,url)) return;
                    } catch(IOException invalid) { /* unsupported navigation */ }
                    stopAttempt("已停止未经确认的跳转，请取消后重试");
                }
                @Override public void onPageCommitVisible(WebView v,String url) {
                    if(v!=web || stopped || saving || routing || !sameSite(url)) return;
                    if(authorization!=null && !authorization.returned()) {
                        status.setText("请在书源页发起授权，返回后点「完成」");
                        return;
                    }
                    enable(true);
                    status.setText(authorization==null?"请核对网址，登录成功后点「完成」。登录状态仅保存在本机。":
                            "已返回书源，点「完成」验证并保存到本机");
                }
                @Override public void onReceivedError(WebView v,WebResourceRequest req,WebResourceError error) {
                    if(v==web && req.isForMainFrame() && !routing) stopAttempt("无法打开登录页，请检查网络和书源地址");
                }
                @Override public void onReceivedHttpError(WebView v,WebResourceRequest req,WebResourceResponse response) {
                    if(v==web && req.isForMainFrame() && !routing && authorization!=null)
                        stopAttempt("授权页面请求失败，原登录状态未变");
                }
                @Override public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail) {
                    message("登录页已关闭，请重新登录");
                    release();
                    finish();
                    return true;
                }
            });
            add(container,web,FULL,0,1);
            web.loadUrl(page);
        } catch(IOException | RuntimeException unavailable) {
            release();
            status.setText("无法启动独立登录页，请更新系统 WebView 后重试");
        }
    }
    private void keep() {
        if(!ready || web==null || stopped || saving || !sameSite(web.getUrl())) return;
        CookieManager cookies=WebViewCompat.getProfile(web).getCookieManager();
        if(authorization==null && android.text.TextUtils.isEmpty(cookies.getCookie(web.getUrl())) &&
                android.text.TextUtils.isEmpty(cookies.getCookie(rule.item.url))) {
            status.setText("未检测到可用的登录会话，请先完成网页登录");
            return;
        }
        enable(false);
        saving=true;
        if(authorization!=null) status.setText("正在向书源确认登录…");
        new Thread(()->{
            try {
                if(authorization!=null && !authorization.verify(cookies)) throw new IOException();
                cookies.flush();
            } catch(Exception failed) {
                runOnUiThread(()->{
                    if(isFinishing() || isDestroyed()) return;
                    saving=false;
                    if(stopped) return;
                    status.setText(authorization==null?"未能保存登录状态，请重试":"书源未确认登录，原登录状态未变");
                    enable(true);
                });
                return;
            }
            runOnUiThread(()->{
                if(isFinishing() || isDestroyed()) return;
                try {
                    if(stopped || web==null || !sameSite(web.getUrl())) return;
                    SourceSessions.save(this,owner,rule,profile,prior);
                    profile=null;
                    setResult(RESULT_OK);
                    message("已在本机保存登录状态");
                } catch(IOException stale) { message("书源或账号已变化，请重新登录"); }
                finish();
            });
        },"source-login-save").start();
    }
    @Override public void onBackPressed() {
        if(!stopped && !saving && !routing && authorization==null && web!=null && web.canGoBack()) web.goBack(); else finish();
    }
    private void release() {
        if(form!=null) { form.close(); form=null; }
        destroyWindow();
        if(authorization!=null) authorization.discardProviders();
        SourceSessions.discard(profile);
        profile=null;
    }
    private void destroyWindow() {
        if(web!=null) {
            if(web.getParent() instanceof ViewGroup parent) parent.removeView(web);
            web.destroy();
            web=null;
        }
    }
    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
