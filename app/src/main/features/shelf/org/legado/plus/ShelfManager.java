// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.app.AlertDialog;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.util.*;
import java.util.concurrent.Executor;
import org.legado.plus.Books.Book;
import org.legado.plus.ShelfGroups.Group;
import static org.legado.plus.Page.*;

/** One projection for both shelf layouts. Selection uses stable book IDs, never grid positions. */
final class ShelfManager {
    static final class Tile {
        final Group group;
        final Book book;
        final boolean pinned;
        final List<Book> members;
        Tile(Group group) {
            this.group=group;
            book=null;
            members=new ArrayList<>();
            pinned=group.pinned;
        }
        Tile(Book book,boolean pinned) {
            this.book=book;
            group=null;
            members=null;
            this.pinned=pinned;
        }
        String name() { return group==null?book.title:group.name; }
    }

    private final HomeActivity page;
    private final Executor io;
    private ShelfGroups state;
    private String groupId="",account;
    private final Set<String> selected=new LinkedHashSet<>();
    private final Map<String,Book> available=new LinkedHashMap<>();
    private List<Group> groups;
    private TextView count,all,move,out,pin,batch;
    private boolean saving;
    private boolean selecting;
    private Group current;

    ShelfManager(HomeActivity page,Executor io,Bundle saved) {
        this.page=page;
        this.io=io;
        if(saved!=null) {
            account=saved.getString("shelfAccount");
            groupId=saved.getString("group","");
            selecting=saved.getBoolean("selecting");
            ArrayList<String> ids=saved.getStringArrayList("selected");
            if(ids!=null) selected.addAll(ids);
        }
    }
    void save(Bundle out) {
        out.putString("shelfAccount",account);
        out.putString("group",groupId);
        out.putBoolean("selecting",selecting);
        out.putStringArrayList("selected",new ArrayList<>(selected));
    }
    Group current() { return current; }
    boolean selecting() { return selecting; }
    String error() { return state.error; }

    void reload() {
        String id=DavAccount.get(page).id;
        if(account!=null && !account.equals(id)) leave("");
        account=id;
        if(selecting && BatchSwitchPanel.started(page)) leave(groupId);
        state=ShelfGroups.load(page);
        groups=state.groups();
        current=null;
        for(Group group:groups) if(group.id.equals(groupId)) current=group;
        if((current==null && !groupId.isEmpty()) || !state.error.isEmpty()) leave("");
    }

    // Input is already in the requested book order. A group occupies the slot
    // of its first member, including when old data puts a book in several groups.
    List<Book> matching(List<Book> items,ShelfView view,boolean applyQuery) {
        List<Book> result=new ArrayList<>();
        for(Book book:items)
            if((current==null || state.contains(current.id,book)) && view.accepts(book,applyQuery))
                result.add(book);
        return result;
    }
    List<Tile> project(List<Book> items,boolean alphabetical,boolean flat) {
        List<Tile> result=new ArrayList<>();
        available.clear();
        List<Tile> folders=new ArrayList<>();
        if(!flat && !selecting && current==null) for(Group group:groups) folders.add(new Tile(group));
        for(Book b:items) {
            boolean grouped=false;
            for(Tile folder:folders) if(state.contains(folder.group.id,b)) {
                if(folder.members.isEmpty()) result.add(folder);
                folder.members.add(b);
                grouped=true;
            }
            if(!grouped) result.add(new Tile(b,state.pinned(b)));
        }
        for(Tile folder:folders) if(folder.members.isEmpty()) result.add(folder);
        if(alphabetical && !folders.isEmpty()) {
            java.text.Collator order=java.text.Collator.getInstance(Locale.CHINA);
            result.sort((a,b)->order.compare(a.name(),b.name()));
        }
        result.sort((a,b)->Boolean.compare(b.pinned,a.pinned));
        if(selecting) {
            for(Tile tile:result) available.put(tile.book.id,tile.book);
            selected.retainAll(available.keySet());
        }
        return result;
    }

    private void leave(String target) {
        groupId=target;
        selecting=false;
        selected.clear();
    }
    boolean back() {
        if(saving) return true;
        if(!selecting && current==null) return false;
        leave(selecting?groupId:"");
        page.shelfChanged(true);
        return true;
    }
    void reset() { leave(""); }
    void enter(Group group) {
        if(saving) return;
        leave(group.id);
        page.shelfChanged(true);
    }

    private TextView link(String title,Runnable click) {
        TextView link=page.line(title,15,GREEN,true);
        link.setGravity(Gravity.CENTER);
        link.setMinimumWidth(page.dp(46));
        link.setMinimumHeight(page.dp(48));
        page.action(link,null,click);
        return link;
    }
    View manage() {
        return link("管理",()->{
            if(saving) return;
            if(!state.error.isEmpty()) { page.message(state.error);return; }
            selecting=true;
            page.shelfChanged(true);
        });
    }
    void selectionTitle(LinearLayout top) {
        top.addView(link("取消",this::back));
        count=page.line("",17,INK,true);
        count.setGravity(Gravity.CENTER);
        page.add(top,count,0,AUTO,1);
        all=link("",()->{
            if(saving) return;
            if(selected.size()==available.size()) selected.clear();
            else selected.addAll(available.keySet());
            page.shelfChanged(false);
        });
        top.addView(all);
    }
    void selectionActions(LinearLayout root,int pad) {
        LinearLayout bar=page.row();
        bar.setPadding(pad,page.dp(10),pad,page.dp(10));
        move=page.button("移入分组",true,()->{
            if(selected.isEmpty()) name(null,Collections.emptyList());
            else destination(selection());
        });
        out=page.button("移出分组",false,()->removeFromGroup(selection()));
        pin=page.button("置顶",false,()->{
            List<Book> books=selection();
            edit("set_pinned",null,null,!allPinned(books),books);
        });
        batch=hasOnline(available.values())?page.button("批量换源",false,()->{
            if(!saving && account.equals(DavAccount.get(page).id))
                BatchSwitchPanel.open(page,selection());
        }):null;
        for(TextView button:new TextView[]{move,out,pin,batch}) {
            if(button==null) continue;
            button.setTextSize(14);
            button.setPadding(page.dp(3),page.dp(8),page.dp(3),page.dp(8));
        }
        int usable=page.getResources().getDisplayMetrics().widthPixels-2*pad-page.dp(18);
        boolean split=batch!=null && usable<4*(move.getPaint().measureText("移入分组")+page.dp(10));
        float weight=batch==null?1.25f:1;
        page.add(bar,move,0,AUTO,weight);
        page.gap(bar,6);
        page.add(bar,out,0,AUTO,weight);
        if(split) {
            bar.setPadding(pad,page.dp(8),pad,page.dp(6));
            root.addView(bar,FULL,AUTO);
            bar=page.row();
            bar.setPadding(pad,0,pad,page.dp(8));
        } else page.gap(bar,6);
        page.add(bar,pin,0,AUTO,1);
        if(batch!=null) {
            page.gap(bar,6);
            page.add(bar,batch,0,AUTO,1);
        }
        root.addView(bar,FULL,AUTO);
        updateActions();
    }
    private static boolean hasOnline(Collection<Book> books) {
        for(Book b:books) if(b.id.startsWith("cloud://")) return true;
        return false;
    }
    private List<Book> selection() {
        List<Book> books=new ArrayList<>();
        for(String id:selected) books.add(available.get(id));
        return books;
    }
    private boolean grouped(Book b) {
        if(current!=null) return true;
        for(Group g:groups) if(state.contains(g.id,b)) return true;
        return false;
    }
    private boolean allPinned(List<Book> books) {
        if(books.isEmpty()) return false;
        for(Book b:books) if(!state.pinned(b)) return false;
        return true;
    }
    private static void enable(View v,boolean active) {
        v.setEnabled(active);
        v.setAlpha(active?1:.43f);
    }
    private void updateActions() {
        List<Book> books=selection();
        count.setText(books.isEmpty()?"管理书架":"已选 "+books.size()+" 本");
        all.setText(!books.isEmpty() && books.size()==available.size()?"全不选":"全选");
        enable(all,!available.isEmpty());
        move.setText(books.isEmpty()?"新建分组":"移入分组");
        pin.setText(allPinned(books)?"取消置顶":"置顶");
        enable(pin,!books.isEmpty());
        if(batch!=null) enable(batch,hasOnline(books));
        boolean someGrouped=false;
        for(Book book:books) if(grouped(book)) { someGrouped=true;break; }
        enable(out,someGrouped);
    }
    void selectable(View row,FrameLayout cover,Book book,String info) {
        CheckBox mark=new CheckBox(page);
        mark.setClickable(false);
        mark.setFocusable(false);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        mark.setElevation(page.dp(4));
        mark.setMinWidth(0);
        mark.setMinHeight(0);
        mark.setPadding(0,0,0,0);
        mark.setBackground(page.fill(WHITE,18));
        FrameLayout.LayoutParams pos=new FrameLayout.LayoutParams(page.dp(32),page.dp(32),Gravity.TOP|Gravity.END);
        pos.setMargins(0,page.dp(4),page.dp(4),0);
        cover.addView(mark,pos);
        Runnable paint=()->{
            boolean checked=selected.contains(book.id);
            mark.setChecked(checked);
            row.setSelected(checked);
            row.setContentDescription(info+(checked?"，已选":"，未选"));
        };
        paint.run();
        page.action(row,null,()->{
            if(saving) return;
            if(!selected.add(book.id)) selected.remove(book.id);
            paint.run();
            updateActions();
        });
    }

    // A sync may refresh the shelf while a dialog is still open.
    private boolean unchanged(ShelfGroups shown) {
        if(saving) return false;
        if(state==shown) return true;
        page.message("书架已更新，请重新选择");
        return false;
    }
    void options(Group group) {
        if(saving) return;
        ShelfGroups shown=state;
        String[] actions={group.pinned?"取消置顶":"置顶分组","重命名","删除分组"};
        new AlertDialog.Builder(page).setTitle(group.name).setItems(actions,(d,i)->{
            if(!unchanged(shown)) return;
            if(i==0) edit("set_group_pinned",group.id,null,!group.pinned,null);
            if(i==1) name(group,null);
            if(i==2) new AlertDialog.Builder(page).setTitle("删除分组「"+group.name+"」？")
                .setMessage("分组中的书仍保留在书架上，阅读进度、书签和笔记不受影响。")
                .setNegativeButton("取消",null).setPositiveButton("删除",(dialog,w)->{
                    if(unchanged(shown)) edit("delete",group.id,null,false,null);
                }).show();
        }).setNegativeButton("取消",null).show();
    }
    void options(Book b,Runnable remove) {
        if(saving) return;
        ShelfGroups shown=state;
        boolean pinned=state.pinned(b);
        List<Book> one=Collections.singletonList(b);
        List<String> choices=new ArrayList<>();
        choices.add("图书详情");
        choices.add(pinned?"取消置顶":"置顶书籍");
        choices.add("移入分组");
        int cover=b.kindle || b.cloud ? choices.size() : -1;
        if(cover>=0) choices.add("更换封面");
        int update=b.online!=null ? choices.size() : -1;
        if(update>=0) choices.add("刷新目录");
        int change=b.online!=null ? choices.size() : -1;
        if(change>=0) choices.add("更换书源");
        int offline=b.online!=null ? choices.size() : -1;
        if(offline>=0) choices.add("离线阅读");
        int export=b.online!=null ? choices.size() : -1;
        if(export>=0) choices.add("导出书籍");
        if(grouped(b)) choices.add("移出分组");
        int archive=choices.size();
        choices.add("移出书架");
        int delete=choices.size();
        choices.add("删除书籍");
        new AlertDialog.Builder(page).setTitle(b.title)
            .setItems(choices.toArray(new String[0]),(d,i)->{
                if(!unchanged(shown)) return;
                if(i==0) BookDetailsPanel.open(page,b);
                else if(i==1) edit("set_pinned",null,null,!pinned,one);
                else if(i==2) destination(one);
                else if(i==cover) page.editCover(b);
                else if(i==update) page.refreshCatalog(one);
                else if(i==change) page.switchSource(b);
                else if(i==offline) page.offline(b);
                else if(i==export) page.exportBook(b);
                else if(i==archive) remove.run();
                else if(i==delete) confirmDelete(shown,b);
                else removeFromGroup(one);
            }).setNegativeButton("取消",null).show();
    }
    private void confirmDelete(ShelfGroups shown,Book book) {
        String owner=account;
        boolean shared=!owner.isEmpty() && (book.cloud || book.kindle);
        Set<String> urls=BookDeletion.family(CloudShelf.journal(page,owner),book.id);
        String editions=urls.size()>1?"包括换源前的版本，共 "+urls.size()+" 个版本。":"";
        String scope=shared?"删除本机和 WebDAV 云端的书籍副本、阅读进度、书签、划线和笔记。其他设备同步后也会删除。":
                "删除本机的书籍副本、阅读进度、书签、划线和笔记。";
        new AlertDialog.Builder(page).setTitle("删除《"+book.title+"》？")
                .setMessage(editions+scope+"\n\n保留阅读统计和书名，导入前的原文件不受影响。此操作无法撤销。")
                .setNegativeButton("取消",null)
                .setPositiveButton("确认删除",(d,w)->{
                    if(!unchanged(shown)) return;
                    saving=true;
                    page.message("正在删除书籍…");
                    Sync.deleteBook(page,owner,book,urls,(unused,status,success)->{
                        saving=false;
                        if(page.isDestroyed() || page.isFinishing()) return;
                        page.shelfChanged(true);
                        page.message(status);
                    });
                }).show();
    }
    private void removeFromGroup(List<Book> books) {
        if(current==null) edit("move_to_group",null,null,false,books);
        else edit("set_membership",current.id,null,false,books);
    }
    private void destination(List<Book> books) {
        ShelfGroups shown=state;
        List<Group> targets=new ArrayList<>();
        for(Group group:groups) if(!group.id.equals(groupId)) targets.add(group);
        targets.sort((a,b)->Boolean.compare(b.pinned,a.pinned));
        String[] choices=new String[targets.size()+1];
        choices[0]="新建分组";
        for(int i=0;i<targets.size();i++) choices[i+1]=targets.get(i).name;
        new AlertDialog.Builder(page).setTitle("将 "+books.size()+" 本书移入分组")
            .setItems(choices,(d,i)->{
                if(!unchanged(shown)) return;
                if(i==0) name(null,books);
                else edit("move_to_group",targets.get(i-1).id,null,false,books);
            }).setNegativeButton("取消",null).show();
    }
    private void name(Group group,List<Book> books) {
        ShelfGroups shown=state;
        EditText input=new EditText(page);
        input.setHint("分组名称");
        input.setSingleLine();
        if(group!=null) { input.setText(group.name);input.setSelectAllOnFocus(true); }
        LinearLayout box=page.column();
        box.setPadding(page.dp(20),page.dp(10),page.dp(20),0);
        box.addView(input,FULL,AUTO);
        AlertDialog dialog=new AlertDialog.Builder(page)
            .setTitle(group==null?"新建分组":"重命名分组").setView(box)
            .setNegativeButton("取消",null).setPositiveButton("确定",null).create();
        dialog.setOnShowListener(d->{
            input.requestFocus();
            View ok=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            ok.setOnClickListener(v->{
                if(!unchanged(shown)) { dialog.dismiss();return; }
                String name=GroupData.trim(input.getText().toString());
                if(name.isEmpty()) { input.setError("请输入分组名称");return; }
                if(!GroupData.validName(name)) { input.setError("请输入有效分组名，最多 96 字节（约 32 个汉字）");return; }
                for(Group other:groups) if(other.name.equals(name) && (group==null || !group.id.equals(other.id))) {
                    input.setError("已有同名分组");return;
                }
                dialog.dismiss();
                if(group==null) edit("create",null,name,false,books);
                else edit("rename",group.id,name,false,null);
            });
            input.setOnEditorActionListener((v,a,e)->ok.performClick());
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        dialog.show();
    }

    private void edit(String action,String id,String name,boolean pinned,List<Book> books) {
        if(saving) return;
        saving=true;
        ShelfGroups snapshot=state;
        String previous=groupId;
        io.execute(()->{
            try {
                String target=snapshot.edit(page,action,id,name,pinned,books);
                page.runOnUiThread(()->{
                    saving=false;
                    if(page.isFinishing() || page.isDestroyed()) return;
                    if(action.equals("delete")) leave("");
                    else if(action.equals("create") || action.equals("move_to_group"))
                        leave(target==null?"":target);
                    else leave(previous);
                    page.shelfChanged(true);
                    if(action.equals("set_membership") || (action.equals("move_to_group") && id==null))
                        page.message("已移出分组，书籍仍在书架");
                });
            } catch(Exception e) {
                page.runOnUiThread(()->{
                    saving=false;
                    if(page.isFinishing() || page.isDestroyed()) return;
                    page.message(e.getMessage()==null?"分组操作失败，请重试":e.getMessage());
                    page.shelfChanged(false);
                });
            }
        });
    }
}
