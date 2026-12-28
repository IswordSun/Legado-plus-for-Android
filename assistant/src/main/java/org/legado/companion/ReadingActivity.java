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
import org.json.JSONArray;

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
    private Button send, sync;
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
        label(content, session.shelfAvailable ? "同步书目与伴读" : "手机伴读", 27, true);
        label(content, "请先与 Kindle 核对网站", 16, false);
        label(content, session.host, 19, true).setTextDirection(View.TEXT_DIRECTION_LTR);
        label(content, session.shelfAvailable ?
                "登录后打开书架或章节，点「同步书目」。只发送选定的书名、书号和章节编号。Kindle 会用自己的书源从章首接着读，登录状态留在手机。" :
                "用手机登录并打开章节。每次确认后，只向这台 Kindle 发送本章标题和正文，登录状态留在手机。", 16, false);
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
        send = action(actions, "发送本章", !session.shelfAvailable, this::extract);
        if (session.shelfAvailable) {
            sync = action(actions, "同步书目", true, this::chooseBooks);
            for (int i=0; i<actions.getChildCount(); i++) {
                Button b = (Button)actions.getChildAt(i);
                b.setPadding(dp(2),0,dp(2),0);
                b.setAutoSizeTextTypeUniformWithConfiguration(11,16,1,android.util.TypedValue.COMPLEX_UNIT_SP);
                b.setSingleLine();
            }
        }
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
                status.setText(session.shelfAvailable?"打开书架或章节，点「同步书目」":"打开章节后，预览并发送正文");
                send.setEnabled(!sending);
                if (sync!=null) sync.setEnabled(!sending);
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

    private boolean samePage(int id, String url) {
        return !ended && web!=null && document==id && url!=null && url.equals(web.getUrl())
                && allowed(Uri.parse(url),true);
    }

    private void chooseBooks() {
        if (web==null || sending || preview!=null || !send.isEnabled()) return;
        final int id=document;
        String url=web.getUrl();
        if (!samePage(id,url)) return;
        String script;
        try (InputStream input=getResources().openRawResource(R.raw.visible_shelf);
             Scanner code=new Scanner(input,"UTF-8")) {
            script=code.useDelimiter("\\A").next();
        } catch (Exception ignored) {status.setText("无法打开书目选择器");return;}
        sync.setEnabled(false);
        send.setEnabled(false);
        web.evaluateJavascript(script, raw -> {
            if (ended || id!=document) return;
            sync.setEnabled(true);
            send.setEnabled(true);
            if (!samePage(id,url)) return;
            try {
                if (raw==null || raw.length()>32768) throw new IllegalArgumentException();
                JSONArray found=new JSONArray(raw);
                JSONArray choices=new JSONArray();
                java.util.Set<String> ids=new java.util.HashSet<>();
                for (int i=0; i<found.length() && i<64; i++) {
                    JSONObject row=found.getJSONObject(i);
                    String title=row.getString("title").trim(), book=row.getString("bookId");
                    String chapter=row.getString("chapterId");
                    if (!ShelfReference.validTitle(title) ||
                            !book.matches("[0-9]{1,24}") || !chapter.matches("[0-9]{0,24}") || !ids.add(book)) continue;
                    choices.put(new JSONObject().put("title",title).put("bookId",book).put("chapterId",chapter));
                }
                if (choices.length()==0) {
                    status.setText("未找到书目，可打开详情页或补填链接");
                    enterBook(id,url);
                    return;
                }
                select(choices,id,url);
            } catch (Exception invalid) {status.setText("无法读取书目，请等网页加载完成后重试");}
        });
    }

    private EditText bookField(LinearLayout fields, String hint, boolean isLink) {
        EditText value=new EditText(this);
        value.setSingleLine();
        value.setHint(hint);
        value.setTextSize(15);
        value.setInputType(InputType.TYPE_CLASS_TEXT | (isLink ? InputType.TYPE_TEXT_VARIATION_URI :
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        value.setSaveEnabled(false);
        value.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        value.setFilters(new InputFilter[]{new InputFilter.LengthFilter(isLink?2048:192)});
        fields.addView(value,-1,-2);
        return value;
    }

    // Some account pages have no public shelf. Never load the supplied links,
    // transfer query strings, or guess the chapter from the order of a list.
    private void enterBook(int id, String url) {
        if (!samePage(id,url) || sending) return;
        ScrollView scroll=new ScrollView(this);
        LinearLayout fields=new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(20),dp(10),dp(20),dp(4));
        scroll.addView(fields,-1,-2);
        EditText title=bookField(fields,"完整书名",false);
        EditText detail=bookField(fields,"书籍详情链接",true);
        EditText reader=bookField(fields,"读到的章节链接（选填）",true);
        String book=ShelfReference.id(url,origin,false), chapter=ShelfReference.id(url,origin,true);
        if (!book.isEmpty()) detail.setText("https://"+origin+"/page/"+book);
        if (!chapter.isEmpty()) reader.setText("https://"+origin+"/reader/"+chapter);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("补填书目")
                .setMessage("使用 "+origin+" 的链接。只提取书号和章节编号，留空章节只同步书目。")
                .setView(scroll).setNegativeButton("取消",null).setPositiveButton("核对书目",null).create();
        preview=dialog;
        dialog.setOnDismissListener(d->{if (preview==dialog) preview=null;});
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if (!samePage(id,url) || sending) {dialog.dismiss();return;}
            String name=title.getText().toString().trim();
            String key=ShelfReference.id(detail.getText().toString(),origin,false);
            String link=reader.getText().toString().trim();
            String position=ShelfReference.id(link,origin,true);
            if (!ShelfReference.validTitle(name)) {title.setError("请填写完整书名");return;}
            if (key.isEmpty()) {detail.setError("请使用本站的 /page/书号 链接");return;}
            if (!link.isEmpty() && position.isEmpty()) {reader.setError("请使用本站的 /reader/章节号 链接");return;}
            try {
                JSONObject row=new JSONObject().put("title",name).put("bookId",key).put("chapterId",position);
                dialog.dismiss();
                select(new JSONArray().put(row),id,url);
            } catch (org.json.JSONException invalid) {title.setError("请检查书名");}
        });
    }

    private void select(JSONArray choices,int id,String url) {
        int n=choices.length();
        String[] labels=new String[n];
        boolean[] checked=new boolean[n];
        for (int i=0;i<n;i++) {
            JSONObject book=choices.optJSONObject(i);
            String chapter=book.optString("chapterId");
            String key=book.optString("bookId");
            labels[i]=book.optString("title")+"\n书号尾号 "+key.substring(Math.max(0,key.length()-5))
                    +(chapter.isEmpty()?"  ·  仅书目":"  ·  含章节位置");
            checked[i]=n==1;
        }
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("选择书目 · 最多 8 本")
                .setMultiChoiceItems(labels,checked,(d,i,on)->checked[i]=on)
                .setNeutralButton("补填链接",(d,i)->enterBook(id,url))
                .setPositiveButton("发送到 Kindle",null).setNegativeButton("取消",null).create();
        preview=dialog;
        dialog.setOnDismissListener(d->{if (preview==dialog) preview=null;});
        dialog.show();
        Button ok=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        ok.setAllCaps(false);
        ok.setFilterTouchesWhenObscured(true);
        ok.setOnClickListener(v->{
            if (!samePage(id,url) || sending) {dialog.dismiss();return;}
            JSONArray selected=new JSONArray();
            for (int i=0;i<n;i++) if (checked[i]) selected.put(choices.optJSONObject(i));
            if (selected.length()<1 || selected.length()>8) {
                dialog.setTitle("请选择 1 至 8 本书");
                return;
            }
            dialog.dismiss();
            sending=true;
            sync.setEnabled(false);
            send.setEnabled(false);
            status.setText("正在发送书目…");
            run(()->session.share(selected),()->{
                release();
                page.removeAllViews();
                label("请在 Kindle 上确认",24,true);
                label("已发送 "+selected.length()+" 本书的书目信息。现在可以关闭手机。Kindle 会用自己的书源核对章节，无法读取的书会单独提示。",16,false);
                action(page,"完成",true,this::finish);
            });
        });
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
        if (sending) {
            ui.postDelayed(this::heartbeat, 10000);
            return;
        }
        run(session::ping, () -> ui.postDelayed(this::heartbeat, 10000));
    }

    private void fail(String message) {
        if (ended) return;
        release();
        page.removeAllViews();
        label(message, 21, true);
        label("请检查 Kindle 是否已收到，再决定是否重新扫码。", 16, false);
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
