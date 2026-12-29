package org.legado.companion;

import android.app.Activity;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int INK=0xff142d25, GREEN=0xff145640, MUTED=0xff53665d, PAPER=0xfffafaf6;
    private static final int SCAN = 1;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private LinearLayout page;
    private ScrollView scroll;
    private int generation;
    private boolean home, checking;
    private Portal current;
    private ReadingSession keyboard;
    private String selectedSource, loginHost;
    private EditText account, password;
    private final Runnable expire = () -> finishPage("配对已过期", "请在 Kindle 上重新打开辅助授权，再扫描新的二维码。");
    private final Runnable expireInput = () -> finishPage("配对已过期", "请在 Kindle 上重新打开手机登录，再扫描新的二维码。");

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!Browser.LAB) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        scroll = new ScrollView(this);
        scroll.setBackgroundColor(PAPER);
        scroll.setOnApplyWindowInsetsListener((v,i) -> {
            v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),
                    i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());
            return i;
        });
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(26),dp(24),dp(26),dp(28));
        scroll.addView(page,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER_HORIZONTAL));
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int width = Math.min(dp(510),r-l-v.getPaddingLeft()-v.getPaddingRight());
            if (width > 0 && width != page.getLayoutParams().width) {
                page.setLayoutParams(new FrameLayout.LayoutParams(width,-2,Gravity.CENTER_HORIZONTAL));
            }
        });
        setContentView(scroll);
        Intent intent=getIntent();
        if ("org.legado.plus.SOURCE_LOGIN".equals(intent.getAction())) {
            if (!getPackageName().equals(getCallingPackage())) { finish();return; }
            String name=intent.getStringExtra("sourceCaption");
            loginHost=intent.getStringExtra("loginHost");
            selectedSource=name==null?"":InputForm.caption(name);
            if (selectedSource.isEmpty() || loginHost==null) {
                text("书源信息不完整，请返回书源管理重新选择。",16,MUTED,28,false);
                action("返回书源管理",true,v->finish());
                return;
            }
        }
        String input = state == null ? Browser.testPair(intent) : null;
        if (input != null) {
            connect(input);
            return;
        }
        startPage();
        // Only an in-app caller can request a shortcut. No URLs or account data.
        if (state == null && getPackageName().equals(getCallingPackage())) {
            String action=getIntent().getAction();
            if ("org.legado.plus.SCAN".equals(action))
                startActivityForResult(new Intent(this,ScanActivity.class),SCAN);
            if ("org.legado.plus.MANUAL".equals(action)) manual(null);
        }
    }

    private int dp(int n) { return Math.round(n*getResources().getDisplayMetrics().density); }

    private void add(View v,int height,int margin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1,height<0 ? -2 : dp(height));
        p.topMargin=dp(margin);
        page.addView(v,p);
    }

    private TextView text(String value,int size,int color,int top,boolean bold) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setLineSpacing(dp(3),1.05f);
        if (bold) label.setTypeface(Typeface.DEFAULT_BOLD);
        add(label,-1,top);
        return label;
    }

    private GradientDrawable box(int color,int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(15));
        bg.setColor(color);
        if (stroke!=0) bg.setStroke(dp(1),stroke);
        return bg;
    }

    private Button action(String title,boolean main,View.OnClickListener click) {
        Button b=new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextSize(17);
        b.setLetterSpacing(0);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(main ? Color.WHITE : GREEN);
        b.setMinHeight(dp(56));
        b.setStateListAnimator(null);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x224e8d70),
                box(main?GREEN:0xffe7eee8,0),null));
        b.setOnClickListener(click);
        add(b,-1,main?26:12);
        return b;
    }

    private void header() {
        page.removeAllViews();
        scroll.scrollTo(0,0);
        home=false;
        boolean embedded = !getPackageName().equals("org.legado.companion");
        TextView brand=text(embedded ? "‹  返回开源阅读plus" : "开源阅读plus · 书源助手",18,GREEN,0,true);
        if (embedded) {
            brand.setMinHeight(dp(44));
            brand.setOnClickListener(v -> { if (!checking) finish(); });
        }
        brand.setCompoundDrawablesWithIntrinsicBounds(R.drawable.book,0,0,0);
        brand.setCompoundDrawablePadding(dp(10));
        brand.setGravity(Gravity.CENTER_VERTICAL);
        if (Browser.LAB) text("本机模拟  ·  仅限虚构账号",13,MUTED,6,false);
    }

    private void reset() {
        generation++;
        current=null;
        checking=false;
        ui.removeCallbacks(expire);
        ui.removeCallbacks(expireInput);
        clearFields();
        if (keyboard != null) {
            io.execute(keyboard::close);
            keyboard=null;
        }
    }

    private void startPage() {
        reset();
        header();
        home=true;
        ImageView art=new ImageView(this);
        art.setImageResource(R.drawable.pair);
        art.setBackground(box(0xffe8efe7,0));
        add(art,192,32);
        if(selectedSource==null) {
            text("连接 Kindle",30,INK,24,true);
            text("连接同一可信 Wi-Fi。在 Kindle 上打开书源登录页，选择「手机登录」后扫码。",16,MUTED,10,false);
        } else {
            text("登录 Kindle 书源",24,INK,22,true);
            text(selectedSource,19,GREEN,10,true).setTextDirection(View.TEXT_DIRECTION_LTR);
            text("两台设备连接同一 Wi-Fi。在 Kindle 的「搜书 → 书源管理」中找到同一书源，点「登录」。",16,MUTED,14,false);
            text(loginHost.isEmpty()?"打开登录表单，点「手机登录」，再用本机扫描配对码。登录状态保存在 Kindle。":
                    "在 Kindle 打开「辅助授权」。只有网站发放设备授权后，Kindle 才能独立访问。",16,MUTED,8,false);
        }
        action("扫描配对码",true,v -> startActivityForResult(new Intent(this,ScanActivity.class),SCAN));
        if(selectedSource==null || !loginHost.isEmpty()) {
            action("手动输入地址和访问码",false,v -> manual(null));
            text("只扫描自己手中 Kindle 的配对码。访问码仅用于辅助授权。",14,MUTED,22,false);
        } else text("没有「手机登录」时，请按 Kindle 上的书源提示操作。",14,MUTED,18,false);
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request==SCAN && result==RESULT_FIRST_USER) {
            if(selectedSource==null || !loginHost.isEmpty()) manual(null);
            else finishPage("请使用手机登录码","账号登录需要扫描 Kindle 上的二维码，不能使用访问码。");
        }
        else if (request==SCAN && result==RESULT_OK && data!=null) {
            String raw=data.getStringExtra("qr");
            if (raw!=null) connect(raw);
        }
    }

    private EditText input(String name,String hint,int type,int max) {
        TextView label=text(name,15,INK,18,true);
        EditText field=new EditText(this);
        field.setId(View.generateViewId());
        label.setLabelFor(field.getId());
        field.setHint(hint);
        field.setSingleLine(true);
        field.setInputType(type);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        field.setSaveEnabled(false);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        if (android.os.Build.VERSION.SDK_INT >= 30)
            field.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        field.setBackground(box(Color.WHITE,0xffbecdc2));
        field.setTextSize(17);
        field.setTextColor(INK);
        field.setHintTextColor(MUTED);
        field.setPadding(dp(14),dp(12),dp(14),dp(12));
        field.setMinHeight(dp(52));
        add(field,-1,8);
        return field;
    }

    private void manual(String error) {
        reset();
        header();
        text("手动配对",28,INK,36,true);
        text(error==null?"输入 Kindle「辅助授权」页面上的地址和 8 位访问码。":error,
                16,error==null?MUTED:0xff973810,10,false);
        EditText address=input("Kindle 地址","192.168.1.12:36852",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI,40);
        EditText pin=input("访问码","8 位数字",InputType.TYPE_CLASS_NUMBER,8);
        action("连接 Kindle",true,v -> {
            String host=address.getText().toString().trim();
            if (!host.startsWith("http://")) host="http://"+host;
            if (!host.endsWith("/")) host+="/";
            String key=pin.getText().toString().trim();
            if (!key.matches("[0-9]{8}")) { pin.setError("请输入 8 位数字"); return; }
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(pin.getWindowToken(),0);
            connect(host+"#"+key);
        });
        action("返回",false,v -> startPage());
    }

    private void waiting(String title) {
        header();
        ProgressBar spinner=new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(GREEN));
        add(spinner,38,84);
        text(title,22,INK,24,true).setGravity(Gravity.CENTER);
        if (!checking) action("取消配对",false,v -> startPage());
    }

    private void clearFields() {
        if (account == null) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(account.getWindowToken(),0);
        account.getText().clear();
        password.getText().clear();
        account=password=null;
    }

    private void connectKeyboard(Pairing pair) {
        waiting("正在核对书源…");
        final int id=generation;
        ReadingSession session=new ReadingSession(pair);
        keyboard=session;
        io.execute(() -> {
            try {
                session.connect(getApplicationContext());
                ui.post(() -> {
                    if (id==generation) showKeyboard(pair,session,id);
                });
            } catch (Exception failed) {
                ui.post(() -> {
                    if (id==generation) finishPage("未能配对","请核对 Wi-Fi，重新打开「手机登录」再扫码。");
                });
            }
        });
    }

    private void showKeyboard(Pairing pair,ReadingSession session,int id) {
        if(selectedSource!=null && !selectedSource.equals(InputForm.caption(session.source))) {
            finishPage("书源不一致","请在 Kindle 上打开「"+selectedSource+"」重新扫码。");
            return;
        }
        header();
        ui.postDelayed(expireInput,165000);
        text(session.loginAvailable ? "登录 Kindle 书源" : "手机填表",27,INK,22,true);
        TextView label=text(session.source,21,GREEN,18,true);
        label.setTextDirection(View.TEXT_DIRECTION_LTR);
        text("书源版本  " + session.revision,15,MUTED,4,false);
        text("请核对 Kindle 上的书源名和版本，只登录信任的书源。账号和密码将加密传给这台 Kindle，" +
                (session.loginAvailable ? "由 Kindle 立即提交给该书源。" : "等你在 Kindle 上确认后提交。"),15,MUTED,14,false);
        // Room for one extra code point, so a long paste cannot silently become
        // a different, valid 1024-byte password before the UTF-8 length check.
        account=input("账号","请输入书源账号",InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,1026);
        password=input("密码","请输入书源密码",InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD,1026);
        account.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_ACTION_NEXT);
        password.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_ACTION_DONE);
        Button fill=action(session.loginAvailable ? "登录到 Kindle" : "填入 Kindle",true,v -> {
            if (id != generation || account == null) return;
            for (EditText field : new EditText[]{account,password}) {
                if (!InputForm.valid(field.getText())) {
                    field.requestFocus();
                    field.setError("请填写有效内容，最多 1024 字节");
                    return;
                }
            }
            final byte[] sealed;
            try {
                sealed=InputForm.seal(pair,account.getText(),password.getText(),session.loginAvailable);
            } catch (Exception failed) {
                finishPage("未能填写","请重新配对后重试。");
                return;
            }
            clearFields();
            ui.removeCallbacks(expireInput);
            checking=true;
            waiting(session.loginAvailable ? "正在等待书源验证…" : "正在填入 Kindle…");
            io.execute(() -> {
                try {
                    String result=session.submit(sealed);
                    ui.post(() -> {
                        if (id!=generation) return;
                        if (!session.loginAvailable) finishPage("请在 Kindle 上确认登录","手机已断开。登录成功后，可直接用 Kindle 搜书和阅读。");
                        else if ("verified".equals(result)) finishPage("Kindle 已登录","现在可以关掉手机，直接在 Kindle 上搜书、在线阅读或下载。");
                        else if ("continueOnKindle".equals(result)) finishPage("请在 Kindle 上继续验证",
                                "书源还需要你确认。手机已断开，可关闭此页。请按 Kindle 屏幕上的提示操作，无需重新配对。");
                        else if ("unverified".equals(result)) finishPage("未能登录","请在 Kindle 上检查书源提示和账号，再重新配对。");
                        else finishPage("未确认登录结果","请在 Kindle 上查看书源状态，或完成后续验证。");
                    });
                } catch (Exception failed) {
                    ui.post(() -> {
                        if (id==generation) finishPage("未收到回执","请在 Kindle 上查看书源状态，确认未登录后再配对。");
                    });
                } finally {
                    java.util.Arrays.fill(sealed,(byte)0);
                }
            });
        });
        fill.setFilterTouchesWhenObscured(true);
        action("取消配对",false,v -> startPage());
    }

    private void connect(String input) {
        final Pairing pair;
        try {
            pair=Pairing.parse(input,Browser.LAB);
        } catch (IllegalArgumentException invalid) {
            if(selectedSource!=null && loginHost.isEmpty()) finishPage("配对码无效","请重新扫描 Kindle 上的手机登录码。");
            else manual("请使用 Kindle 辅助授权页的局域网地址、端口和访问码。");
            return;
        }
        reset();
        if(selectedSource!=null && (loginHost.isEmpty() ? !pair.input : pair.pin==null)) {
            finishPage("配对码类型不符",loginHost.isEmpty()?"请扫描「手机登录」的配对码。":"请扫描「辅助授权」的配对码。");
            return;
        }
        if (pair.input) {
            connectKeyboard(pair);
            return;
        }
        if (pair.key != null) {
            startPage();
            ReadingActivity.launch(this, pair);
            return;
        }
        waiting("正在连接 Kindle…");
        int id=generation;
        io.execute(() -> {
            try {
                Portal portal=new Portal(getApplicationContext(),pair).open();
                ui.post(() -> {
                    if (id!=generation) return;
                    if(selectedSource!=null && !loginHost.equals(portal.host)) {
                        finishPage("授权网站不一致","请确认书源的登录网站与 Kindle 上的域名一致。");
                        return;
                    }
                    current=portal;
                    ui.postDelayed(expire,165000);
                    review(false);
                });
            } catch (Exception ex) {
                ui.post(() -> {
                    if (id!=generation) return;
                    if (ex instanceof Portal.Denied) manual("访问码有误或已过期，请核对 Kindle 屏幕。");
                    else finishPage("未能配对","检查两台设备的 Wi-Fi 连接和授权页面，再重新扫码。");
                });
            }
        });
    }

    private void review(boolean visited) {
        header();
        Portal p=current;
        boolean scan=p.mode.equals("scan"), code=p.mode.equals("code");
        text(visited?"检查设备授权":"核对授权网站",27,INK,32,true);
        TextView domain=text(p.host,18,GREEN,16,true);
        domain.setBackground(box(0xffe5eee6,0));
        domain.setPadding(dp(16),dp(15),dp(16),dp(15));
        domain.setTextDirection(View.TEXT_DIRECTION_LTR);
        if (scan) {
            text("核对 Kindle 上的域名，用网站指定的应用扫描下方二维码。确认后再通知 Kindle。",16,MUTED,16,false);
            ImageView qr=new ImageView(this);
            qr.setImageBitmap(matrix(p));
            qr.setContentDescription("书源授权二维码");
            qr.setBackgroundColor(Color.WHITE);
            add(qr,242,16);
        } else {
            text(code ? "在网站获取授权码，返回这里通知 Kindle。授权码只在 Kindle 上输入。" :
                    visited ? "登录状态留在手机。若网站已同意授权，请通知 Kindle 检查结果。" :
                    "请与 Kindle 屏幕核对域名。打开后在助手内登录，若网站支持设备授权，请按网站提示确认。",
                    16,MUTED,16,false);
        }
        if (scan || visited) action("通知 Kindle 检查",true,v -> confirm());
        if (!scan) {
            action(visited?"重新打开网站":"打开授权网站",!visited,
                    v -> openWebsite(p,code && !Browser.LAB));
            if (!code && !Browser.LAB)
                action("改用系统浏览器",false,v -> openWebsite(p,true));
        }
        action("取消配对",false,v -> startPage());
        text("仅在本次配对中有效，返回 Kindle 可关闭授权页。",14,MUTED,18,false);
    }

    private void openWebsite(Portal p,boolean external) {
        if (current!=p || checking) return;
        try {
            if (external) Browser.openExternal(this,p.target);
            else LoginActivity.launch(this,p.host,p.target);
            review(true);
        } catch (android.content.ActivityNotFoundException | SecurityException | IllegalArgumentException ex) {
            Toast.makeText(this,"无法打开网站，请核对地址或更换浏览器。",Toast.LENGTH_LONG).show();
        }
    }

    private Bitmap matrix(Portal p) {
        int width=p.size+8;
        Bitmap bmp=Bitmap.createBitmap(width,width,Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        for (int n=0;n<p.modules.length;n++)
            if (p.modules[n]==1) bmp.setPixel(4+n%p.size,4+n/p.size,Color.BLACK);
        int k=Math.max(1,Math.min(dp(242),getResources().getDisplayMetrics().widthPixels-dp(52))/width);
        return Bitmap.createScaledBitmap(bmp,width*k,width*k,false);
    }

    private void confirm() {
        Portal p=current;
        if (checking || p==null) return;
        ui.removeCallbacks(expire);
        checking=true;
        waiting("等待 Kindle 回查…");
        int id=generation;
        io.execute(() -> {
            String response;
            try { response=p.confirm(); } catch (Exception failed) { response="unknown"; }
            String result=response;
            ui.post(() -> {
                if (id!=generation) return;
                switch(result) {
                    case "verified": finishPage("Kindle 已获授权","书源已确认授权，可以回到 Kindle 继续阅读。"); break;
                    case "siteSessionRequired": finishPage("仅限手机登录","此书源依赖网站会话，Kindle 没有获得授权。手机浏览器中的登录状态不会传给 Kindle。"); break;
                    case "code": finishPage("请在 Kindle 输入授权码","输入网站给出的授权码，由 Kindle 验证。"); break;
                    case "notified": finishPage("已通知 Kindle","请在 Kindle 上查看授权结果。"); break;
                    case "unverified": finishPage("网站尚未授权","Kindle 未获得新的登录状态。请在 Kindle 上重试。"); break;
                    default: finishPage("未收到验证结果","请先在 Kindle 上检查结果。若仍未授权，请重新配对。");
                }
            });
        });
    }

    private void finishPage(String title,String detail) {
        reset();
        header();
        text(title,27,INK,68,true);
        text(detail,16,MUTED,14,false);
        if(selectedSource!=null) {
            action("返回书源管理",true,v -> finish());
            action("重新配对",false,v -> startPage());
        } else action("返回首页",true,v -> startPage());
    }

    @Override public void onBackPressed() {
        if (home) super.onBackPressed();
        else if (!checking) startPage();
    }

    @Override protected void onPause() {
        if (keyboard!=null) startPage();
        super.onPause();
    }

    @Override protected void onDestroy() {
        reset();
        io.shutdown(); // Allow queued session cleanup to clear the one-use key.
        super.onDestroy();
    }
}
