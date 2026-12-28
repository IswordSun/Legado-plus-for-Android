// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class UpdateActivity extends Page {
    private static final int PERMISSION=7;
    private enum State { CHECKING, CURRENT, FOUND, DOWNLOADING, READY, ERROR }

    // Retain the operation across rotation, never the old page or a permission grant.
    private static final class Session {
        final Context app;
        final ExecutorService worker=Executors.newSingleThreadExecutor();
        final Handler main=new Handler(Looper.getMainLooper());
        UpdateActivity page;
        AppUpdate operation;
        AppUpdate.Release release;
        File apk;
        State state;
        boolean mirror;
        String error="";
        int progress;

        Session(Context context) {
            app=context.getApplicationContext();
            mirror=app.getSharedPreferences("updates",MODE_PRIVATE).getBoolean("mirror",false);
        }
        void display(State next) {
            state=next;
            if(page!=null) page.render();
        }
        void cancel() {
            if(operation!=null) operation.cancel();
            operation=null;
        }
        void localResult(AppUpdate job,Runnable action) {
            main.post(()->{ if(job==operation) action.run(); });
        }
        void start(boolean download) {
            cancel();
            if(!download) release=null;
            AppUpdate.Release requested=release;
            apk=null;
            progress=0;
            AppUpdate job=operation=new AppUpdate(app,mirror);
            display(download?State.DOWNLOADING:State.CHECKING);
            worker.execute(()->{
                try {
                    if(download) {
                        File result=job.download(requested,pct->localResult(job,()->{
                            progress=pct;
                            if(page!=null) page.showProgress();
                        }));
                        localResult(job,()->{ apk=result; display(State.READY); });
                    } else {
                        AppUpdate.Release result=job.latest();
                        localResult(job,()->{ release=result; display(result==null?State.CURRENT:State.FOUND); });
                    }
                } catch(IOException|RuntimeException ex) {
                    localResult(job,()->{
                        error=ex instanceof AppUpdate.Problem?ex.getMessage():
                            "连接失败，请检查网络或切换更新线路";
                        display(State.ERROR);
                    });
                }
            });
        }
    }

    private Session session;
    private LinearLayout content;
    private ProgressBar meter;
    private TextView percent;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root=root(),bar=row();
        bar.setPadding(dp(8),dp(4),dp(16),dp(4));
        tool(bar,"back","返回",this::finish);
        bar.addView(label("在线升级",20,INK,true));
        root.addView(bar,FULL,AUTO);
        ScrollView scroll=new ScrollView(this);
        content=column();
        content.setPadding(dp(22),dp(20),dp(22),dp(28));
        scroll.addView(content,FULL,AUTO);
        add(root,scroll,FULL,0,1);
        session=(Session)getLastNonConfigurationInstance();
        if(session==null) session=new Session(this);
        session.page=this;
        if(session.state==null) session.start(false); else render();
    }
    @Override public Object onRetainNonConfigurationInstance() { return session; }
    @Override protected void onDestroy() {
        if(session.page==this) session.page=null;
        if(!isChangingConfigurations()) {
            session.cancel();
            session.worker.shutdownNow();
        }
        super.onDestroy();
    }

    private void render() {
        content.removeAllViews();
        content.addView(AppCredits.header(this),FULL,AUTO);
        gap(content,20);
        Session s=session;
        boolean busy=s.state==State.DOWNLOADING||s.state==State.CHECKING;
        LinearLayout card=column();
        card.setPadding(dp(18),dp(18),dp(18),dp(18));
        card.setBackground(fill(WHITE,20));
        content.addView(card,FULL,AUTO);
        card.addView(label("当前版本   "+AppUpdate.current(this),14,SUB,false));
        gap(card,8);
        String headline=switch(s.state) {
            case CHECKING -> "正在检查更新…";
            case CURRENT -> "暂无新版本";
            case FOUND -> "发现新版本";
            case DOWNLOADING -> "正在下载更新";
            case READY -> "更新已就绪";
            case ERROR -> s.release==null?"检查失败":"更新未完成";
        };
        TextView status=label(headline,21,INK,true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        card.addView(status);
        if(s.release!=null) {
            gap(card,6);
            card.addView(label(String.format(Locale.ROOT,"v%s   ·   %.1f MiB",s.release.version(),
                    s.release.size()/1048576.0),15,GREEN,true));
        }
        if(s.state==State.DOWNLOADING) {
            gap(card,12);
            meter=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
            card.addView(meter,FULL,dp(12));
            percent=label("",14,SUB,false);
            card.addView(percent);
            showProgress();
        } else if(s.state==State.ERROR||s.state==State.READY) {
            gap(card,10);
            card.addView(label(s.state==State.ERROR?s.error:"文件和应用签名已校验。请在系统安装界面确认更新。",14,
                    s.state==State.ERROR?0xff993921:SUB,false));
        }
        gap(card,18);
        TextView primary=switch(s.state) {
            case CHECKING -> button("取消检查",false,()->{s.cancel(); finish();});
            case CURRENT -> button("重新检查",true,()->s.start(false));
            case FOUND -> button("下载更新",true,()->s.start(true));
            case DOWNLOADING -> button("取消下载",false,()->{s.cancel(); s.display(State.FOUND);});
            case READY -> button("安装更新",true,this::install);
            case ERROR -> button(s.release==null?"重新检查":"重新下载",true,()->s.start(s.release!=null));
        };
        card.addView(primary,FULL,AUTO);
        if(s.release!=null&&!s.release.notes().isEmpty()) {
            gap(card,18);
            rule(card);
            gap(card,14);
            card.addView(label("更新内容",16,INK,true));
            gap(card,6);
            TextView notes=label(s.release.notes(),14,SUB,false);
            notes.setLineSpacing(dp(3),1);
            notes.setTextIsSelectable(true);
            card.addView(notes);
        }
        gap(content,20);
        LinearLayout route=row();
        route.setMinimumHeight(dp(52));
        add(route,label("更新线路",16,INK,true),0,AUTO,1);
        route.addView(label(s.mirror?"加速线路":"GitHub 直连",15,GREEN,false));
        if(!busy) {
            route.addView(new Glyph(this,"next",SUB,16),dp(24),dp(32));
            action(route,"切换更新线路",this::chooseRoute);
        }
        content.addView(route,FULL,AUTO);
        content.addView(label(s.mirror?"通过 gh-proxy.com 获取公开的更新信息和安装包。":
            "仅在此页面检查正式版。连接 GitHub 较慢时，可切换到加速线路。",14,SUB,false));
        gap(content,14);
        TextView link=label("查看 GitHub 发布页",15,GREEN,true);
        link.setMinimumHeight(dp(48));
        link.setGravity(Gravity.CENTER_VERTICAL);
        action(link,null,()->open(new Intent(Intent.ACTION_VIEW,Uri.parse(AppUpdate.RELEASES))));
        content.addView(link);
    }

    private void showProgress() {
        meter.setProgress(session.progress);
        percent.setText(session.progress==100?"正在校验安装包…":session.progress+"%");
    }
    private void chooseRoute() {
        new AlertDialog.Builder(this).setTitle("更新线路").setSingleChoiceItems(
            new String[]{"GitHub 直连","加速线路 · gh-proxy.com"},session.mirror?1:0,(dialog,which)->{
                dialog.dismiss();
                session.mirror=which==1;
                getSharedPreferences("updates",MODE_PRIVATE).edit().putBoolean("mirror",session.mirror).apply();
                session.start(false);
            }).setNegativeButton("取消",null).show();
    }
    private void open(Intent intent) {
        try { startActivity(intent); }
        catch(android.content.ActivityNotFoundException|SecurityException e) { message("系统无法打开，请检查应用权限"); }
    }
    private void install() {
        File file=session.apk;
        if(file==null||!file.isFile()||file.length()!=session.release.size()) {
            message("安装包已失效，请重新下载");
            session.display(State.FOUND);
            return;
        }
        if(!getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this).setTitle("允许安装更新")
                .setMessage("请在系统设置中允许「开源阅读plus」安装应用。返回后仍需由你确认安装。")
                .setNegativeButton("取消",null).setPositiveButton("前往设置",(d,w)->{
                    try {
                        startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:"+getPackageName())),PERMISSION);
                    } catch(android.content.ActivityNotFoundException|SecurityException e) {
                        message("请在系统设置中允许本应用安装更新");
                    }
                }).show();
            return;
        }
        open(new Intent(Intent.ACTION_VIEW).setDataAndType(UpdateProvider.uri(this,file),UpdateProvider.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==PERMISSION && session.state==State.READY && getPackageManager().canRequestPackageInstalls()) install();
    }
}
