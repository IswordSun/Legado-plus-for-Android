// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.concurrent.*;
import org.json.*;
import static org.legado.plus.Page.*;
import static org.legado.plus.SourceReviews.*;

/** A read-only overlay. No requests while reading, and no changes to the text layout. */
final class ReaderReviews {
    private final Page host;
    private final ParagraphBadges badges;
    private final String account;
    private int flags,serial;
    private Dialog dialog;
    private LinearLayout panel;
    private OnlineBook book;
    private TxtPosition page;
    private String title;
    private Online online;
    private Layer current;
    private Future<?> pending;
    private OnlineRequest.Transfer transfer;
    private Future<?> artwork;
    private OnlineRequest.Transfer imageTask;
    private static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(2,2,30,TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    static {WORK.allowCoreThreadTimeOut(true);}

    // At most three levels: summary, discussion, replies. Back restores the exact
    // snapshot (including its scroll offset), even if the server reorders results.
    private static final class Layer {
        final Layer parent;
        final boolean paragraphs;
        final JSONObject mark,comment;
        JSONObject result;
        // Keep only the adjacent downloaded reply page. The first page is
        // already part of the chapter snapshot and never needs another GET.
        JSONObject adjacent;
        int adjacentNumber;
        int number=1,start,y;
        ScrollView scroll;
        Layer(Layer parent,boolean paragraphs,JSONObject mark,JSONObject comment) {
            this.parent=parent;
            this.paragraphs=paragraphs;
            this.mark=mark;
            this.comment=comment;
        }
        boolean summary() { return paragraphs && mark==null; }
        boolean chapterThread() {
            return comment!=null && comment.has("inlineReplies") && comment.has("replyTo");
        }
        void select(JSONObject data,int target) {
            boolean backwards=target<number;
            if(chapterThread() && result!=null && result!=comment) {
                adjacent=result;
                adjacentNumber=number;
            }
            result=data;
            number=target;
            start=y=0;
            JSONArray items=data.optJSONArray(data==comment?"inlineReplies":"items");
            if(backwards && items!=null && items.length()>0) start=(items.length()-1)/20*20;
        }
    }

    ReaderReviews(Page host,OnlineBook initial,View entry,ExecutorService io,ParagraphBadges badges) {
        this.host=host;
        this.badges=badges;
        account=DavAccount.get(host).id;
        io.execute(()->{
            try {
                Online engine=new Online(host);
                String spec=engine.reviewSpec(initial);
                if(spec==null) return;
                int caps=OnlineParser.parse(host,"reviewPlan",spec,"","").optInt("flags");
                if(caps==0) return;
                host.runOnUiThread(()->{
                    if(host.isDestroyed() || host.isFinishing() || !account.equals(DavAccount.get(host).id)) return;
                    online=engine;
                    flags=caps;
                    entry.setVisibility(View.VISIBLE);
                });
            } catch(IOException ignored) { /* Online reviews are optional for cached books. */ }
        });
    }

    void open(OnlineBook book,TxtPosition page,String title,JSONObject mark) {
        if(dialog!=null || flags==0 || !account.equals(DavAccount.get(host).id)) return;
        this.book=book;
        this.page=page;
        this.title=title;
        dialog=new Dialog(host,Page.dialogTheme) {
            @Override public void onBackPressed() { back(); }
        };
        Dialog shown=dialog;
        panel=host.column();
        panel.setBackground(host.fill(PAPER,20));
        panel.setPadding(host.dp(18),host.dp(12),host.dp(18),host.dp(12));
        dialog.setContentView(panel);
        dialog.setOnDismissListener(d->{ if(dialog==shown) clear(); });
        dialog.setCanceledOnTouchOutside(true);
        Window w=dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(0));
        w.setGravity(Gravity.BOTTOM);
        w.setDimAmount(.28f);
        ReaderDisplay.show(dialog);
        View decor=host.getWindow().getDecorView();
        w.setLayout(Math.min(host.dp(620),decor.getWidth()),(int)(decor.getHeight()*.8f));
        if(mark==null) tab(badges.summary()!=null || (flags&CHAPTER)==0);
        else {
            current=new Layer(null,true,mark,null);
            load(1);
        }
    }

    void dismiss() {
        if(dialog!=null) { dialog.dismiss();clear(); }
    }
    private void clear() {
        cancel();
        current=null;
        dialog=null;
        panel=null;
        page=null;
        book=null;
    }
    private void cancel() {
        serial++;
        cancelArtwork();
        if(transfer!=null) transfer.cancel();
        if(pending!=null) pending.cancel(true);
        transfer=null;
        pending=null;
    }
    private void cancelArtwork() {
        if(imageTask!=null) imageTask.cancel();
        if(artwork!=null) artwork.cancel(true);
        imageTask=null;
        artwork=null;
    }
    private void loadArtwork(ReviewEmoji emoji) {
        OnlineBook edition=book;
        OnlineRequest.Transfer task=new OnlineRequest.Transfer(()->online.reviewSpec(edition),true);
        imageTask=task;
        artwork=WORK.submit(()->{
            OnlineRequest.background.set(task);
            try {
                if(emoji.load(host)) host.runOnUiThread(()->{
                    if(imageTask==task && dialog!=null && account.equals(DavAccount.get(host).id)) emoji.display();
                });
            } finally { OnlineRequest.background.remove(); }
        });
    }
    private void back() {
        if(current==null || current.parent==null) {dismiss();return;}
        cancel();
        current=current.parent;
        display();
    }
    private void tab(boolean paragraphs) {
        if(current!=null && current.paragraphs==paragraphs) return;
        current=new Layer(null,paragraphs,null,null);
        if(paragraphs && badges.summary()!=null) {
            cancel();
            current.result=badges.summary();
            display();
        } else load(1);
    }
    private void enter(Layer next) {
        current.y=current.scroll.getScrollY();
        current.scroll=null;
        current=next;
        load(1);
    }

    private JSONObject request(Layer layer,int number,OnlineBook edition,TxtPosition text)
            throws IOException,JSONException {
        String spec=online.reviewSpec(edition);
        if(spec==null) throw new IOException();
        JSONObject query=new JSONObject().put("book",edition.bookUrl).put("chapter",text.chapter)
                .put("page",number).put("summary",layer.summary())
                .put("paragraph",layer.mark==null?0:layer.mark.getInt("paragraph"));
        if(layer.mark!=null) query.put("paragraphData",layer.mark.getString("data"));
        if(layer.comment!=null) query.put("reply",layer.comment.getJSONObject("replyTo"));
        JSONObject plan=OnlineParser.parse(host,"reviewPlan",spec,query.toString(),"");
        if(layer.summary()) query.put("body",text.body);
        for(int hop=0;hop<2;hop++) {
            OnlineRequest response=OnlineRequest.review(host,plan);
            if(plan.has("counts")) query.put("counts",plan.getJSONObject("counts"));
            query.put("url",response.url).put("followed",hop!=0);
            plan=OnlineParser.parse(host,"reviewPage",spec,query.toString(),response.body);
            if(!plan.has("url")) {
                online.reviewSpec(edition);
                return plan;
            }
        }
        throw new IOException();
    }

    private void load(int number) {
        cancel();
        Layer layer=current;
        if(number==1 && layer.comment!=null && layer.comment.has("inlineReplies")) {
            layer.select(layer.comment,1);
            display();
            return;
        }
        if(number==layer.adjacentNumber && layer.adjacent!=null) {
            layer.select(layer.adjacent,number);
            display();
            return;
        }
        if(layer.scroll!=null) layer.y=layer.scroll.getScrollY();
        OnlineBook edition=book;
        TxtPosition text=page;
        int ticket=serial;
        OnlineRequest.Transfer task=new OnlineRequest.Transfer(()->online.reviewSpec(edition),true);
        transfer=task;
        header();
        message("正在读取评论…");
        pending=WORK.submit(()->{
            OnlineRequest.background.set(task);
            try {
                JSONObject data=request(layer,number,edition,text);
                host.runOnUiThread(()->{
                    if(ticket!=serial || dialog==null) return;
                    if(!account.equals(DavAccount.get(host).id)){dismiss();return;}
                    if(number>1 && data.optJSONArray("items")!=null && data.optJSONArray("items").length()==0) {
                        layer.result.remove("more");
                        display();
                        Toast.makeText(host,"已到最后一页",Toast.LENGTH_SHORT).show();
                        return;
                    }
                    layer.select(data,number);
                    display();
                });
            } catch(IOException | JSONException failed) {
                host.runOnUiThread(()->{
                    if(ticket!=serial || dialog==null) return;
                    if(layer.result==null) {
                        header();
                        message(failed instanceof OnlineParser.Problem ? failed.getMessage() : "暂时无法读取评论");
                        panel.addView(host.button("重试",true,()->load(number)),FULL,AUTO);
                    } else {
                        display();
                        Toast.makeText(host,"读取失败，请重试",Toast.LENGTH_SHORT).show();
                    }
                });
            } finally { OnlineRequest.background.remove(); }
        });
    }

    private void header() {
        panel.removeAllViews();
        LinearLayout top=host.row();
        if(current.parent!=null) {
            top.addView(host.button("返回",false,this::back));
            host.gap(top,10);
        }
        String context=current.comment!=null?"回复":current.mark!=null?
                "第 "+current.mark.optInt("paragraph")+" 段":title;
        host.add(top,host.line(context,17,INK,true),0,AUTO,1);
        host.gap(top,10);
        top.addView(host.button("关闭",false,this::dismiss));
        panel.addView(top,FULL,AUTO);
        host.gap(panel,10);
        if(current.parent==null && current.mark==null) {
            LinearLayout tabs=host.row();
            if((flags&CHAPTER)!=0) host.add(tabs,host.button("章评",!current.paragraphs,()->tab(false)),0,AUTO,1);
            if(flags==(CHAPTER|PARAGRAPH)) host.gap(tabs,8);
            if((flags&PARAGRAPH)!=0) host.add(tabs,host.button("段评",current.paragraphs,()->tab(true)),0,AUTO,1);
            panel.addView(tabs,FULL,AUTO);
        }
    }

    private void message(String text) {
        TextView label=host.label(text,16,SUB,false);
        label.setGravity(Gravity.CENTER);
        host.add(panel,label,FULL,0,1);
    }
    private void display() {
        cancelArtwork();
        header();
        Layer layer=current;
        boolean jinjiang=(layer.result==layer.comment?layer.parent.result:layer.result).optBoolean("jinjiang");
        ReviewEmoji emoji=jinjiang?new ReviewEmoji():null;
        JSONArray rows=layer.result.optJSONArray(layer.summary()?"marks":
                layer.result==layer.comment?"inlineReplies":"items");
        if(rows==null || rows.length()==0) {message(layer.summary()?"本章暂无段评":"暂无评论");return;}
        if(layer.summary() && badges.available()) {
            boolean visible=badges.summary()!=null;
            host.gap(panel,8);
            panel.addView(host.button(visible?"隐藏本章段评标记":"在正文显示本章段评",false,()->{
                badges.show(visible?null:layer.result);
                dismiss();
            }),FULL,AUTO);
        }
        ScrollView scroll=layer.scroll=new ScrollView(host);
        host.add(panel,scroll,FULL,0,1);
        LinearLayout list=host.column();
        scroll.addView(list,FULL,AUTO);
        if(layer.parent!=null || layer.mark!=null) {
            TextView quote=host.label(layer.comment!=null?layer.comment.optString("body"):
                    layer.mark.optString("text"),14,SUB,false);
            quote.setMaxLines(3);
            if(emoji!=null && layer.comment!=null) emoji.bind(quote);
            quote.setEllipsize(android.text.TextUtils.TruncateAt.END);
            quote.setBackground(host.fill(SOFT,10));
            quote.setPadding(host.dp(12),host.dp(10),host.dp(12),host.dp(10));
            list.addView(quote,FULL,AUTO);
            if(layer.chapterThread()) {
                host.gap(list,8);
                list.addView(host.label("共 "+layer.comment.optLong("replies")+" 条回复",14,SUB,false));
            }
        }
        int end=Math.min(rows.length(),layer.start+20);
        for(int i=layer.start;i<end;i++) {
            JSONObject row=rows.optJSONObject(i);
            if(row==null) continue;
            if(i>layer.start) host.rule(list);
            host.gap(list,14);
            if(layer.summary()) {
                LinearLayout item=host.column();
                item.addView(host.label("第 "+row.optInt("paragraph")+" 段   ·   "+row.optLong("count")+" 条评论",14,GREEN,true));
                host.gap(item,5);
                item.addView(host.label(row.optString("text"),16,INK,false));
                host.action(item,"查看第 "+row.optInt("paragraph")+" 段评论",()->enter(new Layer(layer,true,row,null)));
                list.addView(item,FULL,AUTO);
            } else {
                String meta=(row.optString("author")+"  "+row.optString("time")).trim();
                if(!meta.isEmpty()) {
                    list.addView(host.label(meta,14,GREEN,true));
                    host.gap(list,6);
                }
                TextView body=host.label(row.optString("body"),16,INK,false);
                if(emoji!=null) emoji.bind(body);
                body.setLineSpacing(host.dp(4),1);
                list.addView(body,FULL,AUTO);
                if(row.optLong("replies")>0) {
                    host.gap(list,8);
                    String label="查看 "+row.optLong("replies")+" 条回复";
                    TextView replies=host.button(label,false,
                            ()->enter(new Layer(layer,layer.paragraphs,layer.mark,row)));
                    replies.setTextSize(14);
                    list.addView(replies,AUTO,AUTO);
                }
            }
            host.gap(list,14);
        }
        if(emoji!=null && emoji.pending()) loadArtwork(emoji);
        int restore=layer.y;
        scroll.post(()->scroll.scrollTo(0,restore));
        boolean prev=layer.start>0 || layer.number>1,more=end<rows.length() || layer.result.optBoolean("more");
        if(!prev && !more) return;
        LinearLayout nav=host.row();
        if(prev) host.add(nav,host.button("上一页",false,()->{
            if(layer.start>0){layer.start-=20;layer.y=0;display();}
            else load(layer.number-1);
        }),0,AUTO,1);
        if(prev && more) host.gap(nav,8);
        if(more) host.add(nav,host.button("下一页",false,()->{
            if(end<rows.length()){layer.start=end;layer.y=0;display();}
            else load(layer.number+1);
        }),0,AUTO,1);
        panel.addView(nav,FULL,AUTO);
    }
}
