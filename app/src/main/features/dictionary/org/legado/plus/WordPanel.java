// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import static org.legado.plus.Page.*;

/** A lookup belongs to one selection, even across a configuration change. */
final class WordPanel {
    private record Answer(Words.Card card,String message) {}
    static final class State {
        final String term;
        final Words words;
        CompletableFuture<Answer> answer;
        State(Context c,String term,String following,String example,String book) {
            this.term=term;
            words=new Words(c);
            answer=CompletableFuture.supplyAsync(()->{
                try {
                    Words.Card card=words.lookup(term,following,example,book);
                    return new Answer(card,card==null?"未找到这个词。可缩小选词范围，或在「我的」中导入词典。":"");
                } catch(IOException e) { return new Answer(null,e.getMessage()); }
            });
        }
        void collect(Words.Card current) {
            answer=CompletableFuture.supplyAsync(()->{
                try { return new Answer(words.collect(current),""); }
                catch(IOException e) { return new Answer(current,e.getMessage()); }
            });
        }
    }

    private final Page p;
    private final Dialog dialog;
    private final State state;
    private final LinearLayout body,actions;
    private final ScrollView scroll;
    private boolean closed;

    WordPanel(Page page,State state,Runnable done) {
        this.p=page;
        this.state=state;
        dialog=new Dialog(p,Page.dialogTheme);
        dialog.getWindow().setBackgroundDrawable(p.fill(PAPER,22));
        LinearLayout root=p.column();
        root.setPadding(p.dp(20),p.dp(19),p.dp(20),p.dp(16));
        scroll=new ScrollView(p);
        body=p.column();
        scroll.addView(body);
        p.add(root,scroll,FULL,AUTO,1);
        p.gap(root,14);
        actions=p.row();
        root.addView(actions);
        dialog.setContentView(root);
        dialog.setOnDismissListener(d->{ if(!closed) { closed=true;done.run(); } });
        if(p instanceof BookActivity) ReaderDisplay.show(dialog);
        else dialog.show();
        int width=Math.min(p.dp(490),p.getWindow().getDecorView().getWidth()-p.dp(32));
        dialog.getWindow().setLayout(width>0?width:FULL,AUTO);
        bind(null);
    }

    void close() {
        closed=true;
        dialog.setOnDismissListener(null);
        dialog.dismiss();
    }

    private void bind(Words.Card previous) {
        render(new Answer(previous,previous==null?"正在查词…":"正在保存…"),true);
        Handler main=new Handler(Looper.getMainLooper());
        state.answer.whenComplete((answer,failure)->main.post(()->{
            if(!closed && dialog.isShowing() && !p.isFinishing() && !p.isDestroyed())
                render(failure==null?answer:new Answer(previous,"词典暂不可用，请稍后重试"),false);
        }));
    }

    private void render(Answer result,boolean loading) {
        Words.Card card=result.card;
        body.removeAllViews();
        actions.removeAllViews();
        scroll.scrollTo(0,0);
        body.addView(p.label("离线词典",13,GREEN,true));
        p.gap(body,6);
        body.addView(p.label(card==null?state.term:card.term(),25,INK,true));
        if(card!=null) {
            String meaning=card.meaning();
            int split=meaning.lastIndexOf("\n\n");
            if(split>=0) {
                p.gap(body,4);
                body.addView(p.label(meaning.substring(split+2),13,SUB,false));
                meaning=meaning.substring(0,split);
            }
            p.gap(body,14);
            p.rule(body);
            p.gap(body,14);
            TextView definition=p.label(meaning,18,INK,false);
            definition.setLineSpacing(p.dp(3),1);
            body.addView(definition);
            if(!card.example().isEmpty()) {
                p.gap(body,16);
                TextView passage=p.label(card.example(),15,INK,false);
                passage.setLineSpacing(p.dp(2),1);
                passage.setBackground(p.fill(SOFT,12));
                passage.setPadding(p.dp(12),p.dp(10),p.dp(12),p.dp(10));
                body.addView(passage);
            }
            if(!card.book().isEmpty()) {
                p.gap(body,6);
                body.addView(p.label("《"+card.book()+"》",13,SUB,false));
            }
            if(card.revision()>0) {
                p.gap(body,14);
                body.addView(p.label("已收录 "+card.hits()+" 次  ·  "+(card.mastered()?"已掌握":"待复习"),13,GREEN,true));
            }
        }
        if(!result.message.isEmpty()) {
            p.gap(body,12);
            body.addView(p.label(result.message,15,SUB,false));
        }
        boolean save=card!=null && card.revision()==0 && !loading;
        p.add(actions,p.button("关闭",!save,dialog::dismiss),0,AUTO,1);
        if(card!=null && !loading) {
            p.gap(actions,10);
            TextView action=p.button(save?"加入生词本":"已入生词本",save,()->{
                state.collect(card);
                bind(card);
            });
            if(!save) {
                action.setEnabled(false);
                action.setClickable(false);
                action.setOnClickListener(null);
            }
            p.add(actions,action,0,AUTO,1.5f);
        }
    }
}
