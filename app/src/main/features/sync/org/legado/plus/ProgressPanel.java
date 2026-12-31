// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.app.Dialog;
import android.app.DialogFragment;
import android.content.Context;
import android.os.Bundle;
import android.widget.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import static org.legado.plus.Page.*;

/** Shared confirmation UI for the shelf, book details and WebDAV settings. */
public final class ProgressPanel extends DialogFragment {
    interface Reader { void readSelected(String owner,String id,boolean useLocal); }
    private static final ExecutorService IO=Executors.newSingleThreadExecutor();
    private static final String TAG="book-progress";
    private String selected;

    static void show(Page page,String owner,String id,String local) {
        if(page.getFragmentManager().findFragmentByTag(TAG)!=null) return;
        Bundle args=new Bundle();
        args.putString("owner",owner);
        args.putString("id",id);
        args.putString("local",local);
        ProgressPanel panel=new ProgressPanel();
        panel.setArguments(args);
        panel.show(page.getFragmentManager(),TAG);
    }

    @Override public Dialog onCreateDialog(Bundle state) {
        Page page=(Page)getActivity();
        Context app=page.getApplicationContext();
        String owner=getArguments().getString("owner"),id=getArguments().getString("id");
        String local=getArguments().getString("local");
        boolean reading=page instanceof Reader;
        LinearLayout body=page.column();
        body.setPadding(page.dp(20),page.dp(12),page.dp(20),page.dp(6));
        TextView status=page.label("正在读取进度…",14,SUB,false);
        body.addView(status,FULL,AUTO);
        ScrollView scroll=new ScrollView(page);
        scroll.addView(body,FULL,AUTO);
        AlertDialog.Builder builder=new AlertDialog.Builder(page).setTitle("选择阅读进度")
                .setView(scroll).setNegativeButton("取消",null)
                .setPositiveButton(reading?"保留并阅读":"保留进度",null);
        if(reading && local!=null) builder.setNeutralButton("先读本机",(d,w)->
                ((Reader)page).readSelected(owner,local,true));
        AlertDialog dialog=builder.create();
        dialog.setOnShowListener(d->{
            Button confirm=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            confirm.setEnabled(false);
            IO.execute(()->{
                try {
                    ProgressChoice draft=new ProgressChoice(app,owner,id);
                    page.runOnUiThread(()->{
                        if(!alive(page,dialog)) return;
                        body.removeAllViews();
                        body.addView(page.line(draft.name,17,INK,true),FULL,AUTO);
                        page.gap(body,6);
                        status.setText("保留一处进度，其他设备同步后将从这里续读。");
                        body.addView(status,FULL,AUTO);
                        RadioGroup group=new RadioGroup(page);
                        for(ProgressChoice.Option option:draft.options) {
                            page.gap(group,10);
                            RadioButton button=new RadioButton(page);
                            button.setId(android.view.View.generateViewId());
                            button.setTextSize(15);
                            button.setTextColor(option.enabled?INK:SUB);
                            String source=option.here?"本机":"云端";
                            button.setText(source+" · "+option.title+"\n"+option.sample+
                                    (option.hint.isEmpty()?"":"\n"+option.hint));
                            button.setPadding(page.dp(6),page.dp(12),page.dp(8),page.dp(12));
                            button.setBackground(page.fill(Page.SOFT,12));
                            button.setEnabled(option.enabled);
                            button.setOnCheckedChangeListener((v,checked)->{
                                v.setBackground(page.fill(checked?SOFT:Page.SOFT,12));
                                if(checked) {
                                    selected=option.revision;
                                    confirm.setEnabled(true);
                                }
                            });
                            group.addView(button,FULL,AUTO);
                        }
                        body.addView(group,FULL,AUTO);
                        confirm.setOnClickListener(v->{
                            confirm.setEnabled(false);
                            setCancelable(false);
                            for(int i=0;i<group.getChildCount();i++) group.getChildAt(i).setEnabled(false);
                            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(false);
                            status.setText("正在核对并保存进度…");
                            scroll.scrollTo(0,0);
                            Sync.resolve(page,draft,selected,(ignored,message,ok)->{
                                if(!alive(page,dialog)) return;
                                dismissAllowingStateLoss();
                                if(page instanceof Reader reader) {
                                    if(page instanceof HomeActivity home) home.shelfChanged(false);
                                    if(ok) reader.readSelected(owner,draft.url,false);
                                    else page.message(message);
                                } else ((CloudActivity)page).choiceResult(message,ok);
                            });
                        });
                    });
                } catch(Exception failure) {
                    page.runOnUiThread(()->{
                        if(alive(page,dialog)) status.setText(Sync.failure(failure));
                    });
                }
            });
        });
        return dialog;
    }

    private boolean alive(Page page,AlertDialog dialog) {
        return isAdded() && !page.isFinishing() && !page.isDestroyed() && dialog.isShowing();
    }
}
