// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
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
    private final View reader;
    ReaderDevicePanel(Page host,View reader) {
        this.host=host;
        settings=host.getSharedPreferences("reader-device",0);
        this.reader=reader;
        if(settings.getBoolean(ReaderDisplay.ENABLED,false))
            ReaderDisplay.apply(reader,ReaderDisplay.level(settings));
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
    private void preview(int level) {
        ReaderDisplay.apply(reader,level);
        if(dialog!=null) ReaderDisplay.apply(dialog.getWindow().getDecorView(),level);
    }
    private void temperature(LinearLayout panel) {
        Switch enabled=switchRow(panel,"护眼模式",settings.getBoolean(ReaderDisplay.ENABLED,false));
        LinearLayout controls=host.column(),row=host.row();
        TextView value=host.label("",14,GREEN,true);
        host.add(row,host.label("色温",15,INK,false),0,AUTO,1);
        row.addView(value);
        controls.addView(row);
        LinearLayout scale=host.row();
        scale.addView(host.label("原色",13,SUB,false));
        SeekBar bar=new SeekBar(host);
        bar.setContentDescription("色温滑杆");
        bar.setMax(100);
        bar.setProgress(ReaderDisplay.level(settings));
        bar.setThumbTintList(ColorStateList.valueOf(GREEN));
        bar.setProgressTintList(ColorStateList.valueOf(GREEN));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        value.setText(bar.getProgress()+"%");
        host.add(scale,bar,0,host.dp(48),1);
        scale.addView(host.label("偏暖",13,SUB,false));
        controls.addView(scale);
        controls.setVisibility(enabled.isChecked()?View.VISIBLE:View.GONE);
        panel.addView(controls);
        enabled.setOnCheckedChangeListener((button,on)->{
            settings.edit().putBoolean(ReaderDisplay.ENABLED,on).apply();
            controls.setVisibility(on?View.VISIBLE:View.GONE);
            preview(on?bar.getProgress():0);
        });
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            private boolean dragging;
            private void save() {
                settings.edit().putInt(ReaderDisplay.LEVEL,bar.getProgress()).apply();
            }
            @Override public void onProgressChanged(SeekBar b,int level,boolean user) {
                value.setText(level+"%");
                if(enabled.isChecked()) preview(level);
                if(user && !dragging) save();
            }
            @Override public void onStartTrackingTouch(SeekBar b) {dragging=true;}
            @Override public void onStopTrackingTouch(SeekBar b) {dragging=false;save();}
        });
    }
    private void keepAwake(boolean yes) {
        if(yes) host.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else host.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private Switch switchRow(LinearLayout parent,String name,boolean initial) {
        host.rule(parent);
        Switch v=new Switch(host);
        v.setText(name);
        v.setTextColor(INK);
        v.setTextSize(16);
        v.setChecked(initial);
        parent.addView(v,FULL,host.dp(52));
        return v;
    }
    private Switch toggle(LinearLayout parent,String name,String key,boolean initial) {
        Switch v=switchRow(parent,name,initial);
        v.setOnCheckedChangeListener((button,value)->{
            settings.edit().putBoolean(key,value).apply();
            if(key.equals("awake")) keepAwake(value);
        });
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
        temperature(panel);
        panel.addView(host.label("仅调节阅读界面的色温，亮度跟随系统。",13,SUB,false));
        host.gap(panel,12);
        if(!picture) {
            Switch paging=toggle(panel,"左右翻页","pages",before);
            TextView hint=host.label("关闭后上下滚动。到底再上滑继续，到顶再下滑返回。轻点中央呼出菜单。",13,SUB,false);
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
        // Keep the page visible as a live reference when adjusting warmth.
        w.setDimAmount(.12f);
        w.setBackgroundDrawable(host.fill(PAPER,22));
        ReaderDisplay.show(dialog);
        w.setLayout(Math.min(host.dp(540),host.getResources().getDisplayMetrics().widthPixels),AUTO);
    }
    private Switch volumeSwitch(LinearLayout panel) {
        Switch volume=toggle(panel,"音量键翻页","volume",volume());
        panel.addView(host.label("音量减翻到下一页，音量加返回上一页。",13,SUB,false));
        host.gap(panel,12);
        return volume;
    }
}
