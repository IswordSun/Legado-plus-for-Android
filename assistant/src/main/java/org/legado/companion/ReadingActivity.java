package org.legado.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground-only session. The phone user chooses the website, navigates and approves each preview. */
public final class ReadingActivity extends Activity {
    private static final int GREEN=0xff145640, INK=0xff142d25, PAPER=0xfffafaf6;
    private static Pairing pending; // single-use handoff on main thread, never saved in the activity intent
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private ReadingSession session;
    private volatile boolean ended;
    private LinearLayout page;
    private TextView status;
    private Button send;
    private WebView web;
    private String origin, extraction;
    private int document;
    private AlertDialog preview, link;
    private boolean sending;

    static void launch(Activity from, Pairing pair) {
        pending = pair;
        from.startActivity(new Intent(from, ReadingActivity.class));
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Pairing pair = pending;
        pending = null;
        if (pair == null || state != null) { finish(); return; }
        if (!Browser.LAB) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(PAPER);
        page.setOnApplyWindowInsetsListener((v,i) -> {
            v.setPadding(i.getSystemWindowInsetLeft(), i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(), i.getSystemWindowInsetBottom());
            return i;
        });
        setContentView(page);
        label("正在连接 Kindle…", 22, true);
        session = new ReadingSession(pair);
        run(() -> session.connect(getApplicationContext()), () -> {
            confirmWebsite();
            ui.postDelayed(this::heartbeat, 10000);
        });
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private TextView label(String text, int size, boolean bold) {
        return label(page, text, size, bold);
    }

    private TextView label(LinearLayout parent, String text, int size, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(bold ? GREEN : INK);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(dp(18), dp(10), dp(18), dp(10));
        parent.addView(v, -1, -2);
        return v;
    }

    private Button action(LinearLayout parent, String name, boolean primary, Runnable listener) {
        Button b = new Button(this);
        b.setText(name);
        b.setTextSize(16);
        b.setTextColor(primary ? 0xffffffff : GREEN);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(primary ? GREEN : 0xffe7eee8);
        b.setBackground(bg);
        b.setOnClickListener(v -> listener.run());
        boolean row = parent.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(row ? 0 : -1, -2, row ? 1 : 0);
        p.setMargins(dp(row ? 6 : 18), dp(6), dp(row ? 6 : 18), dp(8));
        parent.addView(b,p);
        return b;
    }

    private void confirmWebsite() {
        page.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(6), dp(24), dp(6), dp(20));
        scroll.addView(content, -1, -2);
        page.addView(scroll, -1, -1);
        label(content, "手机伴读", 27, true);
        label(content, "请先与 Kindle 核对网站", 16, false);
        label(content, session.host, 19, true).setTextDirection(View.TEXT_DIRECTION_LTR);
        label(content, "用手机登录并打开章节。每次确认后，只向这台 Kindle 发送本章标题和正文，登录状态留在手机。", 16, false);
        label(content, "切换应用或锁屏会结束伴读。如需退出账号，请在网站内操作。", 15, false);
        CheckBox awake = new CheckBox(this);
        awake.setText("伴读时保持手机亮屏（最多一小时）");
        awake.setTextColor(INK);
        awake.setPadding(dp(6), dp(8), dp(8), dp(8));
        awake.setOnCheckedChangeListener((button, checked) -> page.setKeepScreenOn(checked));
        content.addView(awake, -1, -2);
        action(content, "打开阅读网站", true, this::open);
        action(content, "停止辅助", false, this::stop);
    }

    private void open() {
        try (InputStream input = getResources().openRawResource(R.raw.visible_chapter);
             Scanner code = new Scanner(input, "UTF-8")) {
            extraction = code.useDelimiter("\\A").next();
            web = new WebView(this);
        } catch (RuntimeException | java.io.IOException ex) {
            fail("系统网页组件不可用");
            return;
        }
        page.removeAllViews();
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        page.addView(bar, -1, -2);
        TextView name = label(bar, session.host, 15, true);
        name.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        name.setTextDirection(View.TEXT_DIRECTION_LTR);
        Button openLink = action(bar, "打开链接", false, this::openLink);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams)openLink.getLayoutParams();
        params.weight = 0;
        params.width = dp(104);
        openLink.setLayoutParams(params);
        page.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        status = label("打开章节后，预览并发送正文", 14, false);
        status.setGravity(Gravity.CENTER);
        LinearLayout actions = new LinearLayout(this);
        actions.setPadding(dp(8), 0, dp(8), dp(6));
        page.addView(actions, -1, -2);
        action(actions, "停止辅助", false, this::stop);
        send = action(actions, "发送本章", true, this::extract);
        Uri target = Uri.parse(session.target);
        origin = target.getEncodedAuthority();
        WebSettings settings = web.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        web.setSaveEnabled(false);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                boolean block = !allowed(r.getUrl(), r.isForMainFrame());
                if (block && r.isForMainFrame()) status.setText("仅支持在已核对的网站内阅读");
                return block;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                if (allowed(r.getUrl(), r.isForMainFrame())) return null;
                return new WebResourceResponse("text/plain", "utf-8", 403, "Blocked", null,
                        new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
                document++;
                dismissPreview();
                if (ended) return;
                if (!allowed(Uri.parse(url), true)) {
                    v.stopLoading();
                    fail("网站已跳转到其他地址，伴读已停止");
                    return;
                }
                status.setText("打开章节后，预览并发送正文");
                send.setEnabled(!sending);
            }
            @Override public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) {
                fail("网页组件已关闭");
                return true;
            }
        });
        web.loadUrl(session.target);
    }

    // Some sites land on an account dashboard. The user may paste a book
    // link on the phone, but neither the Kindle nor a source can drive it.
    private void openLink() {
        if (web == null || sending || link != null) return;
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setHint("https://" + session.host + "/…");
        address.setSaveEnabled(false);
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2048)});
        link = new AlertDialog.Builder(this).setTitle("打开站内书籍或章节")
                .setMessage("仅限 " + session.host).setView(address)
                .setNegativeButton("取消", null).setPositiveButton("打开", null).show();
        link.setOnDismissListener(d -> link = null);
        address.requestFocus();
        link.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String target;
            try {
                String url = address.getText().toString().trim();
                target = Browser.webTarget(Pairing.checkTarget(url, session.host, Browser.LAB));
                if (!allowed(Uri.parse(target), true)) throw new IllegalArgumentException();
            } catch (IllegalArgumentException | SecurityException error) {
                link.setMessage("请使用已核对网站的 HTTPS 链接");
                address.selectAll();
                return;
            }
            link.dismiss();
            web.loadUrl(target);
        });
    }

    private boolean allowed(Uri uri, boolean main) {
        return "https".equals(uri.getScheme()) &&
                ((!main && !Browser.LAB) || origin.equals(uri.getEncodedAuthority()));
    }

    private void extract() {
        if (web == null || sending || web.getUrl() == null || !allowed(Uri.parse(web.getUrl()), true)) return;
        final int id = document;
        send.setEnabled(false);
        web.evaluateJavascript(extraction, raw -> {
            if (ended || id != document) return;
            send.setEnabled(true);
            if (web.getUrl() == null || !allowed(Uri.parse(web.getUrl()), true)) return;
            if (raw == null) {
                status.setText("网页未返回正文，请等加载完成后再试");
                return;
            }
            try {
                JSONObject article = new JSONObject(raw);
                String title = article.optString("title", "").trim();
                String text = article.optString("text", "").trim();
                if (article.optBoolean("oversize") || title.getBytes(StandardCharsets.UTF_8).length > 512 ||
                        text.getBytes(StandardCharsets.UTF_8).length > 81920 ||
                        article.toString().getBytes(StandardCharsets.UTF_8).length > 102000) {
                    status.setText("本章过长，未发送");
                    return;
                }
                if (!title.isEmpty() && !text.isEmpty()) {
                    preview(title, text);
                    return;
                }
            } catch (org.json.JSONException ignored) { }
            status.setText("本页未找到可发送的正文");
        });
    }

    private void preview(String title, String text) {
        ScrollView body = new ScrollView(this);
        TextView view = new TextView(this);
        view.setText(title + "\n\n" + text);
        view.setTextColor(INK);
        view.setTextSize(16);
        view.setLineSpacing(dp(4), 1);
        view.setPadding(dp(24), dp(12), dp(24), dp(12));
        body.addView(view);
        preview = new AlertDialog.Builder(this).setTitle("发送到 Kindle").setView(body)
                .setNegativeButton("取消", null).setPositiveButton("确认发送", (d,which) -> {
                    sending = true;
                    send.setEnabled(false);
                    status.setText("正在发送…");
                    run(() -> session.send(title, text), () -> {
                        status.setText("已发送本章");
                        sending = false;
                        send.setEnabled(true);
                    });
                }).show();
        preview.setOnDismissListener(d -> preview = null);
    }

    private interface Request { void perform() throws Exception; }

    private void run(Request request, Runnable complete) {
        if (ended) return;
        io.execute(() -> {
            if (ended) return;
            try {
                request.perform();
                ui.post(() -> { if (!ended) complete.run(); });
            } catch (Exception error) {
                ui.post(() -> fail("与 Kindle 的连接已断开"));
            }
        });
    }

    private void heartbeat() {
        run(session::ping, () -> ui.postDelayed(this::heartbeat, 10000));
    }

    private void fail(String message) {
        if (ended) return;
        release();
        page.removeAllViews();
        label(message, 21, true);
        label("请在 Kindle 重新打开手机伴读，再扫描新的配对码。", 16, false);
        action(page, "返回首页", true, this::finish);
    }

    private void dismissPreview() {
        if (preview != null) preview.dismiss();
    }

    private void release() {
        if (ended) return;
        ended = true;
        if (page != null) page.setKeepScreenOn(false);
        ui.removeCallbacksAndMessages(null);
        dismissPreview();
        if (link != null) link.dismiss();
        if (web != null) {
            page.removeView(web);
            web.destroy();
            web = null;
        }
        if (session != null) io.execute(session::close);
        io.shutdown();
    }

    private void stop() {
        release();
        finish();
    }

    @Override public void onBackPressed() {
        if (web != null && web.canGoBack()) web.goBack();
        else stop();
    }

    @Override protected void onStop() {
        super.onStop();
        stop();
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
