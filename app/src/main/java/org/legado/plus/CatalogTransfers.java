// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.view.View;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;

/** A page-local selection. File links, which can expire, never go into saved state. */
final class CatalogTransfers {
    private static final int LIMIT=50;
    private record Item(String id,URL url,String file,String title,CatalogBlobs.File blob) {
        String display(int number) { return title.isEmpty()?"图书附件 "+number:title; }
        String description(int number) { return display(number)+"\n"+url.getAuthority()+
                (blob==null?"":" · 仅当前网页有效"); }
    }
    private final CatalogActivity page;
    final CatalogBlobs blobs;
    private final SharedPreferences prefs;
    private final String owner,key,origin,profile;
    private final TextView status,review,retry;
    private final LinearLayout tray;
    private final LinkedHashMap<String,Item> selected=new LinkedHashMap<>();
    // Only stable queue entries are retryable. Never store a failed URL or a server response.
    private final Map<String,String> errors=new HashMap<>();
    private AlertDialog prompt;
    private AlertDialog temporaryPrompt;
    private CatalogDownload job;
    private CatalogHistory receipts;
    private boolean checking;
    private int document;
    private boolean closed;

    CatalogTransfers(CatalogActivity page,SharedPreferences prefs,String owner,String key,
                     String origin,String profile,TextView status,LinearLayout body) {
        this.page=page;
        blobs=new CatalogBlobs(page,origin,this);
        this.prefs=prefs;
        this.owner=owner;
        this.key=key;
        this.origin=origin;
        this.profile=profile;
        this.status=status;
        tray=page.row();
        tray.setPadding(page.dp(12),page.dp(6),page.dp(12),page.dp(6));
        review=page.button("",false,this::review);
        page.add(tray,review,0,Page.AUTO,1);
        page.gap(tray,10);
        retry=page.button("",false,this::retryFailed);
        LinearLayout.LayoutParams space=new LinearLayout.LayoutParams(Page.AUTO,Page.AUTO);
        space.setMarginEnd(page.dp(10));
        tray.addView(retry,space);
        tray.addView(page.button("全部下载",true,this::start));
        body.addView(tray);
        refresh();
    }

    private void refresh() {
        errors.keySet().retainAll(selected.keySet());
        retry.setVisibility(errors.isEmpty()?View.GONE:View.VISIBLE);
        retry.setText("重试 · "+errors.size());
        tray.setVisibility(selected.isEmpty()?View.GONE:View.VISIBLE);
        review.setText("待下载 · "+selected.size());
    }

    private void show(AlertDialog.Builder builder) {
        prompt=builder.create();
        prompt.setOnDismissListener(d->{
            if(prompt==d) prompt=null;
            if(temporaryPrompt==d) temporaryPrompt=null;
        });
        prompt.show();
    }

    void offer(String link,String disposition,String mime) {
        if(link!=null && link.startsWith("blob:")) {
            blobs.offer(link,android.webkit.URLUtil.guessFileName(link,disposition,mime));
            return;
        }
        try {
            URL url=CatalogDownload.checked(page,link);
            propose(url,CatalogAttachment.resolve(url,disposition,null,mime),"");
        } catch(IOException bad) { page.message("请选择可下载的电子书或漫画文件"); }
    }

    void propose(URL url,String hint,String label) {
        Item item=linkItem(url,hint,label);
        checkDownloads(List.of(item),local->propose(item,local.get(0)));
    }

    // Both callers are background workers. Reuse the index throughout one site visit.
    private synchronized CatalogHistory history() {
        if(receipts==null) receipts=new CatalogHistory(prefs,key,profile);
        return receipts;
    }

    private void checkDownloads(List<Item> items,Consumer<Map<Integer,CatalogHistory.Match>> ready) {
        if(closed || checking || prompt!=null) return;
        Map<Integer,CatalogHistory.Match> local=new HashMap<>();
        if(!prefs.contains(key+".imports")) {
            ready.accept(local);
            return;
        }
        int version=document;
        checking=true;
        new Thread(()->{
            try {
                Books library=new Books(page);
                CatalogHistory history=history();
                for(int i=0;i<items.size();i++) {
                    Item item=items.get(i);
                    CatalogHistory.Match match=history.match(page,library,owner,item.id,item.url);
                    if(match!=null) local.put(i,match);
                }
            } finally {
                page.runOnUiThread(()->{
                    checking=false;
                    if(!closed && version==document && prompt==null && !page.isFinishing() && !page.isDestroyed())
                        ready.accept(local);
                });
            }
        },"catalog-local").start();
    }

    private static Item linkItem(URL url,String hint,String label) {
        String id=CatalogLink.identity(url);
        String file=CatalogAttachment.valid(hint);
        if(file.isEmpty()) file=CatalogAttachment.nameInPath(url);
        String title=file.isEmpty()?CatalogAttachment.label(label):file;
        if(title.length()>80) title=title.substring(0,80)+"…";
        return new Item(id,url,file,title,null);
    }

    void proposeBlob(CatalogBlobs.File blob,URL site,String name) {
        propose(new Item(blob.id(),site,name,name,blob),null);
    }

    void newDocument() {
        if(closed) return;
        document++;
        blobs.reset(false);
        boolean removed=selected.values().removeIf(item->item.blob!=null);
        if(temporaryPrompt!=null && temporaryPrompt==prompt) {
            temporaryPrompt.dismiss();
            removed=true;
        }
        if(removed) {
            refresh();
            page.message("已移除上一页的临时文件");
        }
    }

    private void propose(Item item,CatalogHistory.Match match) {
        String localId=match==null?null:match.id();
        Item previous=selected.get(item.id);
        if(previous!=null) {
            if(prompt==null && !closed && !CatalogLink.exact(previous.url).equals(CatalogLink.exact(item.url))) {
                selected.put(item.id,new Item(item.id,item.url,previous.file,previous.title,null));
                errors.remove(item.id);
                refresh();
                status.setText("已更新待下载链接");
            } else if(localId==null) page.message("已在待下载列表");
            if(localId==null) return;
        }
        if(closed || prompt!=null || page.isFinishing() || page.isDestroyed() || (localId==null && selected.size()>=LIMIT)) {
            blobs.release(item.blob);
            if(selected.size()>=LIMIT) page.message("请先下载已选的 "+LIMIT+" 个文件");
            return;
        }
        String description=item.description(selected.size()+1);
        if(match!=null) {
            String title=CatalogAttachment.label(match.title());
            if(title.length()>80) title=title.substring(0,80)+"…";
            if(!title.isEmpty() && !title.equals(item.title)) description=title+"\n"+description;
        }
        AlertDialog.Builder dialog=new AlertDialog.Builder(page,Page.dialogTheme)
                .setTitle(localId!=null?"本机已下载":"下载到书架").setMessage(description)
                .setOnCancelListener(d->blobs.release(item.blob))
                .setNegativeButton("取消",(d,i)->blobs.release(item.blob));
        if(localId!=null)
            dialog.setPositiveButton("继续阅读",(d,i)->page.readSelected(owner,localId,false));
        if(selected.isEmpty()) {
            var single=new ArrayList<>(List.of(item));
            if(localId!=null) dialog.setNeutralButton("重新下载",(d,i)->begin(single,false));
            else dialog.setNeutralButton("加入待下载",(d,i)->select(item))
                       .setPositiveButton("下载",(d,i)->begin(single,false));
        } else if(localId==null) dialog.setPositiveButton("加入待下载",(d,i)->select(item));
        else if(previous==null && selected.size()<LIMIT) dialog.setNeutralButton("加入待下载",(d,i)->select(item));
        show(dialog);
        if(item.blob!=null) temporaryPrompt=prompt;
    }

    private void select(Item item) {
        selected.put(item.id,item);
        refresh();
    }

    // Only inspect rendered anchors on explicit request. Do not click, probe or run site actions.
    private static final String VOLUMES="""
        (() => {
          const items=[], seen=new Set();
          let budget=256*1024;
          for (const a of document.querySelectorAll('a[href]')) {
            if (a.origin!==location.origin || a.protocol!==location.protocol ||
                a.username || a.password || a.href.length>16384) continue;
            const marked=a.hasAttribute('download');
            if (!marked && !/\\.(?:epub|mobi|azw3|cbz|pdf)$|\\/(?:attachment|download|dl)(?:\\.php)?(?:\\/|$)/i.test(a.pathname)) continue;
            const id=a.href.split('#')[0];
            if (seen.has(id) || !a.getClientRects().length || getComputedStyle(a).visibility!=='visible' ||
                a.closest('[hidden],[inert],[aria-hidden="true"]')) continue;
            const title=(a.innerText || a.title || a.getAttribute('aria-label') || '').trim().slice(0,80);
            const row=[id,marked,a.download.slice(0,250),title];
            budget-=JSON.stringify(row).length;
            if (items.length>=500 || budget<0) return [items,true];
            items.push(row);
            seen.add(id);
          }
          return [items,false];
        })()
        """;

    void pickVolumes(WebView browser) {
        if(closed || prompt!=null) return;
        if(selected.size()>=LIMIT) { page.message("请先下载已选的 "+LIMIT+" 个文件"); return; }
        int version=document;
        browser.evaluateJavascript(VOLUMES,data->{
            if(closed || version!=document || prompt!=null || page.isFinishing() || page.isDestroyed()) return;
            LinkedHashMap<String,Item> found=new LinkedHashMap<>();
            HashMap<String,String> labels=new HashMap<>();
            HashSet<String> titles=new HashSet<>(), repeated=new HashSet<>();
            boolean truncated;
            try {
                JSONArray result=new JSONArray(data==null?"":data);
                JSONArray links=result.getJSONArray(0);
                truncated=result.getBoolean(1);
                for(int i=0;i<links.length();i++) {
                    try {
                        JSONArray row=links.getJSONArray(i);
                        URL url=CatalogDownload.checked(page,row.getString(0));
                        if(!OnlineRequest.sameOrigin(origin,url.toString())) continue;
                        if(!row.getBoolean(1) && !CatalogAttachment.isFile(url) && !CatalogAttachment.isDownload(url)) continue;
                        Item item=linkItem(url,row.getString(2),row.getString(3));
                        if(found.putIfAbsent(item.id,item)==null) {
                            labels.put(item.id,CatalogAttachment.label(row.getString(3)));
                            if(!titles.add(item.title)) repeated.add(item.title);
                        }
                    } catch(IOException|JSONException ignored) { /* Skip individual unsupported links. */ }
                }
            } catch(JSONException invalid) {
                status.setText("请等分卷页加载完成后再选卷");
                return;
            }
            if(found.isEmpty()) {
                status.setText("未识别到分卷链接，请打开分卷页或直接点站内下载");
                return;
            }
            int ordinal=0;
            for(var entry:found.entrySet()) {
                ordinal++;
                Item item=entry.getValue();
                if(!repeated.contains(item.title) || item.title.isEmpty()) continue;
                String label=labels.get(item.id);
                if(label.isEmpty() || label.equals(item.title)) label="#"+ordinal;
                entry.setValue(new Item(item.id,item.url,item.file,label+" · "+item.title,null));
            }
            found.keySet().removeAll(selected.keySet());
            if(found.isEmpty()) {
                status.setText("本页识别到的卷都已加入待下载");
                return;
            }
            ArrayList<Item> items=new ArrayList<>(found.values());
            checkDownloads(items,local->chooseVolumes(items,truncated,local,labels));
        });
    }

    private void chooseVolumes(ArrayList<Item> items,boolean truncated,Map<Integer,CatalogHistory.Match> local,
                               Map<String,String> labels) {
        VolumeSelection selection=new VolumeSelection(Math.min(LIMIT-selected.size(),items.size()));
        String[] titles=new String[items.size()];
        for(int i=0;i<items.size();i++) {
            Item item=items.get(i);
            String label=labels.get(item.id);
            selection.add(label,item.file,local.containsKey(i));
            String title=item.display(i+1);
            if(!item.file.isEmpty() && title.equals(item.file) && !title.contains(label) && VolumeSelection.kind(item.file).equals("其他")
                    && !VolumeSelection.kind(label).equals("其他")) title=label+" · "+title;
            titles[i]=(local.containsKey(i)?"已下载 · ":"")+title;
        }
        VolumePicker picker=new VolumePicker(page,selection,titles,truncated);
        show(new AlertDialog.Builder(page,Page.dialogTheme).setCustomTitle(picker.header())
                .setMultiChoiceItems(titles,null,(d,i,on)->{})
                .setNeutralButton("全选",null)
                .setNegativeButton("取消",null)
                .setPositiveButton("加入待下载",(d,which)->{
                    for(int i=0;i<items.size() && selected.size()<LIMIT;i++) if(selection.chosen(i)) {
                        Item item=items.get(i);
                        selected.put(item.id,item);
                    }
                    refresh();
                }));
        temporaryPrompt=prompt;
        picker.bind(prompt);
    }

    private void review() {
        if(prompt!=null) return;
        ArrayList<Item> items=new ArrayList<>(selected.values());
        CharSequence[] titles=new CharSequence[items.size()];
        boolean[] keep=new boolean[items.size()];
        for(int i=0;i<items.size();i++) {
            Item item=items.get(i);
            titles[i]=withReason(item.description(i+1),errors.get(item.id));
            keep[i]=true;
        }
        show(new AlertDialog.Builder(page,Page.dialogTheme).setTitle("取消勾选以移除")
                .setMultiChoiceItems(titles,keep,(d,i,on)->keep[i]=on)
                .setNegativeButton("取消",null)
                .setPositiveButton("完成",(d,i)->{
                    for(int n=0;n<keep.length;n++) if(!keep[n]) {
                        Item item=items.get(n);
                        selected.remove(item.id);
                        blobs.release(item.blob);
                    }
                    refresh();
                }));
        if(items.stream().anyMatch(item->item.blob!=null)) temporaryPrompt=prompt;
    }

    void leave(Runnable next) {
        if(closed || prompt!=null) return;
        if(selected.isEmpty()) { next.run(); return; }
        show(new AlertDialog.Builder(page,Page.dialogTheme).setTitle("离开会清空待下载列表")
                .setMessage("已加入书架的文件会保留。").setNegativeButton("取消",null)
                .setPositiveButton("离开",(d,i)->next.run()));
    }

    private void start() {
        if(prompt==null && !selected.isEmpty()) begin(new ArrayList<>(selected.values()),true);
    }

    private static CharSequence withReason(String label,String reason) {
        if(reason==null) return label;
        var text=new android.text.SpannableString(label+"\n"+reason);
        int first=label.length()+1;
        int flags=android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
        text.setSpan(new android.text.style.RelativeSizeSpan(.8f),first,text.length(),flags);
        text.setSpan(new android.text.style.ForegroundColorSpan(Page.SUB),first,text.length(),flags);
        return text;
    }

    private void retryFailed() {
        if(closed || prompt!=null || errors.isEmpty()) return;
        ArrayList<Item> failed=new ArrayList<>();
        ArrayList<CharSequence> labels=new ArrayList<>();
        int number=0;
        for(Item item:selected.values()) {
            number++;
            String reason=errors.get(item.id);
            if(reason==null) continue;
            failed.add(item);
            labels.add(withReason(item.display(number),reason));
        }
        if(failed.isEmpty()) return;
        boolean[] checked=new boolean[failed.size()];
        java.util.Arrays.fill(checked,true);
        show(new AlertDialog.Builder(page,Page.dialogTheme).setTitle("选择要重试的文件")
                .setMultiChoiceItems(labels.toArray(new CharSequence[0]),checked,(d,i,on)->{
                    checked[i]=on;
                    boolean any=false;
                    for(boolean value:checked) any|=value;
                    ((AlertDialog)d).getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(any);
                })
                .setNegativeButton("取消",null)
                .setPositiveButton("重试所选",(d,i)->{
                    ArrayList<Item> tasks=new ArrayList<>();
                    for(int n=0;n<checked.length;n++) if(checked[n]) tasks.add(failed.get(n));
                    if(!tasks.isEmpty()) begin(tasks,true);
                }));
        var list=prompt.getListView();
        list.setDivider(new android.graphics.drawable.ColorDrawable(Page.LINE));
        list.setDividerHeight(1);
    }

    private void begin(ArrayList<Item> items,boolean batch) {
        show(new AlertDialog.Builder(page,Page.dialogTheme).setTitle("下载到书架")
                .setMessage("准备下载").setCancelable(false).setNegativeButton("取消下载",null));
        next(items,batch,0,0);
    }

    // The UI thread owns the selection. Process one file at a time and remove it only after import.
    private void next(ArrayList<Item> items,boolean batch,int index,int failed) {
        Item item=items.get(index);
        AlertDialog progress=prompt;
        progress.setTitle((batch?(index+1)+" / "+items.size()+"  ":"")+item.display(index+1));
        progress.setMessage("准备下载");
        var stop=progress.getButton(AlertDialog.BUTTON_NEGATIVE);
        stop.setEnabled(true);
        CatalogDownload transfer=new CatalogDownload(page,owner,(source,value)->page.runOnUiThread(()->{
            if(closed || prompt!=progress || job!=source) return;
            progress.setMessage(value);
            stop.setEnabled(!value.equals(CatalogDownload.IMPORTING));
        }));
        job=transfer;
        stop.setOnClickListener(v->{
            if(transfer.cancel()) {
                if(!batch) blobs.release(item.blob);
                finishProgress(batch?"已取消，未完成的文件仍在待下载列表":"已取消下载");
            }
        });
        new Thread(()->{
            String failure=null;
            boolean pause=false;
            try {
                if(item.blob!=null) {
                    Books.Book added=transfer.importBlob(blobs.open(item.blob),item.blob.size(),item.file);
                    history().remember(null,added);
                } else {
                    SourceSessions site=SourceSessions.forCatalog(prefs,key,origin,profile,item.url);
                    Books.Book added=transfer.run(item.url,item.file,site);
                    history().remember(item.id,added);
                }
            } catch(CatalogDownload.Failure e) {
                failure=e.getMessage();
                pause=e.pauseBatch;
            } catch(java.net.SocketTimeoutException timeout) {
                failure="下载超时，请检查网络后重试";
            } catch(java.net.UnknownHostException|java.net.ConnectException offline) {
                failure="无法连接站点，请检查网络后重试";
                pause=true;
            } catch(IOException|RuntimeException bad) {
                failure=item.blob!=null?"临时文件无效，请在站内重新生成":"下载失败，请重新选择有效的图书直链";
            }
            String error=failure;
            boolean paused=pause;
            page.runOnUiThread(()->{
                if(closed || job!=transfer || page.isDestroyed()) return;
                if(error==null || item.blob!=null) {
                    blobs.release(item.blob);
                    selected.remove(item.id);
                    errors.remove(item.id);
                } else if(batch) errors.put(item.id,error);
                if(error==null) page.setResult(CatalogActivity.RESULT_OK);
                int failures=failed+(error==null?0:1);
                if(paused) finishProgress(error);
                else if(index+1<items.size()) next(items,batch,index+1,failures);
                else if(failures==0 && selected.isEmpty()) {
                    finishProgress("已加入书架");
                    page.finish();
                } else if(failures==0) finishProgress("已加入 "+items.size()+" 本，剩余 "+selected.size()+" 本待下载");
                else if(!batch) finishProgress(error);
                else {
                    long retryable=items.stream().filter(i->errors.containsKey(i.id)).count();
                    String hint=retryable>0?"，可重试":"";
                    if(retryable<failures) hint+="，失效的临时文件请重新生成";
                    finishProgress("已加入 "+(items.size()-failures)+" 本，"+failures+" 本失败"+hint);
                }
            });
        },"catalog-download").start();
    }

    private void finishProgress(String message) {
        job=null;
        prompt.dismiss();
        prompt=null;
        refresh();
        status.setText(message);
    }

    void close() {
        closed=true;
        blobs.reset(true);
        if(job!=null) job.cancel();
        if(prompt!=null) prompt.dismiss();
        selected.clear();
        errors.clear();
    }
}
