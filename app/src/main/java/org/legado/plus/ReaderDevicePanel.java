// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import static org.legado.plus.Page.*;

/** Preferences apply to the reader window only, never to Android's global brightness. */
final class ReaderDevicePanel {
    private final Page host;
    private final SharedPreferences settings;
    private Dialog dialog;
    ReaderDevicePanel(Page host) {
        this.host=host;
        settings=host.getSharedPreferences("reader-device",0);
        brightness(settings.getInt("light",0));
        keepAwake(settings.getBoolean("awake",false));
    }
    boolean pages() { return settings.getBoolean("pages",true); }
    boolean volume() { return settings.getBoolean("volume",false); }
    boolean whole() { return settings.getBoolean("whole",false); }
    void whole(boolean value) {settings.edit().putBoolean("whole",value).apply();}
    boolean animate() { return settings.getBoolean("animate",true); }
    boolean leftNext() { return settings.getBoolean("left",false); }
    boolean simplified() { return settings.getBoolean("simplified",false); }
    void simplified(boolean value) {settings.edit().putBoolean("simplified",value).apply();}
    private void brightness(int value) {
        Window w=host.getWindow();
        WindowManager.LayoutParams p=w.getAttributes();
        p.screenBrightness=value==0?-1f:Math.max(.03f,value/100f);
        w.setAttributes(p);
        if(dialog!=null) {
            WindowManager.LayoutParams sheet=dialog.getWindow().getAttributes();
            sheet.screenBrightness=p.screenBrightness;
            dialog.getWindow().setAttributes(sheet);
        }
    }
    private void keepAwake(boolean yes) {
        if(yes) host.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else host.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private Switch toggle(LinearLayout parent,String name,String key,boolean initial) {
        host.rule(parent);
        Switch v=new Switch(host);
        v.setText(name);
        v.setTextColor(INK);
        v.setTextSize(16);
        v.setChecked(initial);
        v.setOnCheckedChangeListener((button,value)->{
            settings.edit().putBoolean(key,value).apply();
            if(key.equals("awake")) keepAwake(value);
        });
        parent.addView(v,FULL,host.dp(52));
        return v;
    }
    void close() {if(dialog!=null) dialog.dismiss();}
    void show(boolean picture,Runnable changed) {
        if(dialog!=null) return;
        boolean before=pages();
        dialog=new Dialog(host);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll=new ScrollView(host);
        LinearLayout panel=host.column(),head=host.row();
        scroll.addView(panel);
        panel.setPadding(host.dp(22),host.dp(12),host.dp(22),host.dp(16));
        host.add(head,host.line("设备",20,INK,true),0,AUTO,1);
        head.addView(host.button("完成",false,this::close));
        panel.addView(head);
        TextView title=host.line("",15,GREEN,true);
        int value=settings.getInt("light",0);
        title.setText(lightText(value));
        panel.addView(title,FULL,host.dp(36));
        SeekBar light=new SeekBar(host);
        light.setMax(100);
        light.setProgress(value);
        light.setContentDescription("阅读亮度");
        light.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar,int n,boolean user) {
                if(!user) return;
                brightness(n);
                title.setText(lightText(n));
                settings.edit().putInt("light",n).apply();
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        panel.addView(light,FULL,host.dp(44));
        if(!picture) {
            Switch paging=toggle(panel,"左右翻页","pages",before);
            TextView hint=host.label("关闭后改为上下滚动。轻点屏幕中央可呼出菜单。",13,SUB,false);
            panel.addView(hint);
            host.gap(panel,12);
            Switch animation=toggle(panel,"翻页动画","animate",animate());
            Switch left=toggle(panel,"左侧点击下一页","left",leftNext());
            Switch volume=volumeSwitch(panel);
            animation.setEnabled(before);
            left.setEnabled(before);
            volume.setEnabled(before);
            paging.setOnCheckedChangeListener((button,pages)->{
                settings.edit().putBoolean("pages",pages).apply();
                animation.setEnabled(pages);
                left.setEnabled(pages);
                volume.setEnabled(pages);
            });
        } else volumeSwitch(panel);
        toggle(panel,"阅读时保持屏幕常亮","awake",settings.getBoolean("awake",false));
        dialog.setContentView(scroll);
        dialog.setOnDismissListener(d->{
            dialog=null;
            if(before!=pages() && !host.isFinishing() && !host.isDestroyed()) changed.run();
        });
        Window w=dialog.getWindow();
        w.setGravity(Gravity.BOTTOM);
        w.setBackgroundDrawable(host.fill(PAPER,22));
        dialog.show();
        w.setLayout(Math.min(host.dp(540),host.getResources().getDisplayMetrics().widthPixels),AUTO);
    }
    private Switch volumeSwitch(LinearLayout panel) {
        Switch volume=toggle(panel,"音量键翻页","volume",volume());
        panel.addView(host.label("音量减翻到下一页，音量加返回上一页。",13,SUB,false));
        host.gap(panel,12);
        return volume;
    }
    private String lightText(int value) { return "亮度    "+(value==0?"跟随系统":value+"%"); }
}
