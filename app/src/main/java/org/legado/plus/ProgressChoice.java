// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.*;
import org.json.*;
import org.legado.plus.Books.Book;

/** A read-only view of a single conflict. Never infer ownership from map order. */
final class ProgressChoice {
    static final String STALE="阅读进度已变化，请重新确认";
    final String owner,id,url,name;
    private final String local;
    private final int offset;
    private final Set<String> revisions=new HashSet<>();
    final List<Option> options=new ArrayList<>();

    static final class Option {
        final String revision,title,sample;
        final boolean here,enabled;
        final int section;
        String hint;

        Option(String revision,String title,String sample,String hint,boolean here,boolean enabled,int section) {
            this.revision=revision;
            this.title=title;
            this.sample=sample;
            this.hint=hint;
            this.here=here;
            this.enabled=enabled;
            this.section=section;
        }
    }

    static JSONObject conflicts(SharedPreferences journal) throws JSONException {
        return new JSONObject(journal.getString("conflicts","{}"));
    }

    private static String localRow(Context c,String url) {
        return c.getSharedPreferences("books-v1",0).getString(url,null);
    }

    private static int offset(Context c,String url) {
        return c.getSharedPreferences("home",0).getInt("offset:"+url,0);
    }

    // Older projections didn't include the book URL in the conflict.
    private String address(SharedPreferences journal,JSONObject row) throws JSONException {
        String value=row.optString("url");
        if(!value.isEmpty() && id.equals(CloudShelf.id(value))) return value;
        JSONArray shelf=new JSONArray(journal.getString("shelf","[]"));
        for(int i=0;i<shelf.length();i++) {
            String candidate=shelf.getJSONArray(i).getString(0);
            if(id.equals(CloudShelf.id(candidate))) return candidate;
        }
        throw new JSONException("book");
    }

    // Called on a worker thread. Only consult the local catalogue and cached chapters.
    ProgressChoice(Context c,String owner,String id) throws Exception {
        this.owner=owner;
        this.id=id;
        SharedPreferences journal=CloudShelf.journal(c,owner);
        JSONObject row=conflicts(journal).optJSONObject(id);
        if(row==null) throw new Dav.Problem(STALE);
        name=ReaderNotes.label(row.getString("name"),"阅读进度");
        url=address(journal,row);
        local=localRow(c,url);
        offset=offset(c,url);
        JSONObject positions=row.getJSONObject("positions");
        for(Iterator<String> it=positions.keys();it.hasNext();) revisions.add(it.next());
        check(c);
        Books store=new Books(c);
        Book b=store.local(url);
        if(local!=null && b==null) throw new Dav.Problem("本机书籍信息不完整，请重新同步");
        List<String> titles=b==null?Collections.emptyList():store.chapters(b);
        ProgressPreview preview=b==null?null:new ProgressPreview(store,b);
        String here="";
        if(b!=null && b.kindle && b.chapter>=0 && b.chapter<b.count && offset>=0 && (b.percent>0 || b.lastOpened>0)) {
            JSONObject anchor=Books.anchorLoaded(b,b.chapter,offset,b.percent==100,preview.load(b.chapter).position());
            if(anchor!=null) here=Wire.revision(anchor);
        }
        int ordinal=0;
        for(Iterator<String> it=positions.keys();it.hasNext();) {
            String key=it.next();
            JSONObject a=positions.getJSONObject(key);
            int index=b==null?Books.chapterIndex(null,url,a.getString("chapter")):Books.checkedChapter(b,a);
            String fallback=index<0?"位置 "+(++ordinal):"第 "+(index+1)+" 章";
            String title=index>=0 && index<titles.size()?ReaderNotes.label(titles.get(index),fallback):fallback;
            boolean enabled=b==null?url.startsWith("cloud://") || index>=0:index>=0 && index<titles.size();
            String hint=enabled?"":"当前目录中找不到这一章";
            String sample=a.getString("context").trim().replaceAll("\\s+"," ");
            int section=-1;
            if(enabled && b!=null) {
                try {
                    ProgressPreview.Page page=preview.load(index);
                    int[] at=Books.locateLoaded(b,index,a,page.position());
                    if(at==null) {
                        if(b.online!=null && page.position()==null) hint="打开时加载本章";
                        else { enabled=false; hint="本机正文无法定位此处"; }
                    } else if(page.position()!=null) {
                        var part=page.at(at[1],title);
                        title=part.title();
                        section=part.fromByte();
                        sample=part.text();
                    }
                } catch(IOException unavailable) {
                    enabled=false;
                    hint="本机暂时无法读取本章";
                }
            }
            if(enabled && a.has("finishedChapter")) hint="已读完";
            if(sample.isEmpty()) sample=a.getInt("offset")==0?"章首":"暂无原文片段";
            options.add(new Option(key,title,sample,hint,key.equals(here),enabled,section));
        }
        if(options.size()==2) {
            JSONObject a=positions.getJSONObject(options.get(0).revision);
            JSONObject b2=positions.getJSONObject(options.get(1).revision);
            if(options.get(0).section>=0 && options.get(0).section==options.get(1).section &&
                    a.getString("chapter").equals(b2.getString("chapter")) &&
                    a.getString("document").equals(b2.getString("document")) && a.getInt("offset")!=b2.getInt("offset")) {
                int later=a.getInt("offset")>b2.getInt("offset")?0:1;
                for(int i=0;i<2;i++) {
                    Option o=options.get(i);
                    if(o.enabled) o.hint=(i==later?"同章靠后":"同章靠前")+(o.hint.isEmpty()?"":" · "+o.hint);
                }
            }
        }
        options.sort(Comparator.comparing(o->!o.here));
        check(c);
    }

    boolean selectable(String key) {
        for(Option option:options) if(option.enabled && option.revision.equals(key)) return true;
        return false;
    }

    boolean matches(JSONObject positions) throws JSONException {
        if(positions==null || positions.length()<2 || positions.length()!=revisions.size()) return false;
        for(String key:revisions) {
            if(!positions.has(key) || !key.equals(Wire.revision(positions.getJSONObject(key)))) return false;
        }
        return true;
    }

    void check(Context c) throws Exception {
        DavAccount current=DavAccount.get(c);
        if(owner.isEmpty() || !current.library || !owner.equals(current.id))
            throw new Dav.Problem("同步账号或设置已更改，请重新同步");
        SharedPreferences journal=CloudShelf.journal(c,owner);
        if(journal.getBoolean("hidden:"+id,false) || Sync.active(url)) throw new Dav.Problem(STALE);
        if(journal.contains("dirty:"+id)) throw new Dav.Problem("本机有新进度，请先同步再选择");
        JSONObject row=conflicts(journal).optJSONObject(id);
        if(row==null || !matches(row.optJSONObject("positions")) || !Objects.equals(local,localRow(c,url))
                || offset!=offset(c,url)) throw new Dav.Problem(STALE);
    }
}
