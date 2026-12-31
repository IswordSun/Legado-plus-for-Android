// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import org.json.JSONException;
import org.json.JSONObject;
import org.legado.plus.Books.Book;

/** One private pair of reading positions per account and book. Never sent to DAV. */
final class ResumeTrail {
    private static int offset(Context c,Book b) {
        return c.getSharedPreferences("home",0).getInt("offset:"+b.id,0);
    }

    private static boolean same(JSONObject a,JSONObject b) {
        return a!=null && b!=null && a.optString("chapter").equals(b.optString("chapter"))
                && a.optInt("offset")==b.optInt("offset")
                && (a.optInt("offset")==0 || a.optString("document").equals(b.optString("document")));
    }

    // Prepare off the UI thread. Only commit alongside the revision actually applied.
    static String capture(Context c,String owner,Books store,Book b,JSONObject received,int[] at) {
        if(at==null) return null;
        int pos=offset(c,b);
        boolean read=b.percent>0 || b.chapter>0 || pos>0;
        if(read && b.chapter==at[0] && pos==at[1]) return null; // Includes our own upload.
        SharedPreferences journal=CloudShelf.journal(c,owner);
        String raw=journal.getString("resume:"+CloudShelf.id(b.id),null);
        JSONObject previous=null;
        if(read) {
            try {
                previous=store.anchor(b,b.chapter,pos,b.percent==100);
                if(raw!=null) {
                    JSONObject old=new JSONObject(raw);
                    if(!old.optBoolean("continued") && same(previous,old.optJSONObject("received")))
                        previous=old.optJSONObject("previous");
                }
            } catch(IOException | JSONException unavailable) {
                // Missing cached text must not block a valid incoming position.
            }
        }
        try {
            return new JSONObject().put("received",received)
                    .put("previous",same(previous,received)?null:previous).toString();
        } catch(JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    static SharedPreferences.Editor acknowledge(SharedPreferences.Editor edit,String id,String revision,String trail) {
        if(trail!=null) edit.putString("resume:"+id,trail);
        return edit.putString("seen:"+id,revision);
    }

    static boolean pendingReturn(Context c,DavAccount account,Book b) {
        if(!account.library || b.cloudState==3) return false;
        String raw=CloudShelf.journal(c,account.id).getString("dirty:"+CloudShelf.id(b.id),null);
        if(raw==null) return false;
        try {
            JSONObject change=new JSONObject(raw);
            return change.optBoolean("restored") && change.optInt("chapter",-1)==b.chapter
                    && change.optInt("offset",-1)==offset(c,b);
        } catch(JSONException invalid) { return false; }
    }

    private static final class Passage {
        final int chapter,offset,percent;
        final JSONObject anchor;
        final String title,text,nearby;

        Passage(Context c,ProgressPreview preview,Book b,List<String> names,JSONObject target,int pos) throws IOException {
            chapter=target==null?b.chapter:Books.checkedChapter(b,target);
            if(chapter<0 || chapter>=names.size()) throw new IOException();
            var loaded=preview.load(chapter);
            TxtPosition page=loaded.position();
            if(page==null && !b.fixed(chapter)) throw new IOException();
            if(target!=null) {
                int[] at=Books.locateLoaded(b,chapter,target,page);
                if(at==null) throw new IOException();
                offset=at[1];
                percent=b.percent==100?100:Math.min(99,at[2]);
            } else {
                offset=pos;
                percent=b.percent;
            }
            anchor=Books.anchorLoaded(b,chapter,offset,percent==100,page);
            if(anchor==null) throw new IOException();
            var part=loaded.at(offset,ReaderNotes.label(names.get(chapter),"第 "+(chapter+1)+" 章"));
            title=part.title();
            text=part.text();
            nearby=target==null?Marks.nearby(c,b.id,anchor,part.fromByte(),part.toByte(),loaded):"";
        }
    }

    final String heading,title,text,quote,otherTitle,otherText,button;
    private final String owner,url,id,raw,row,seen,dirty;
    private final Passage here,other;
    private final boolean back;

    record Details(String chapters,ResumeTrail trail) {}

    static Details details(Context c,String owner,Book b) {
        if(b==null || b.cloud) return new Details("",null);
        Books store=new Books(c);
        ProgressPreview preview=new ProgressPreview(store,b);
        return new Details(preview.chapterStatus(offset(c,b)),preview(c,owner,b,store,preview));
    }

    private static ResumeTrail preview(Context c,String owner,Book b,Books store,ProgressPreview preview) {
        if(b==null || !b.kindle || b.cloud || b.cloudState==3 || owner.isEmpty()) return null;
        SharedPreferences journal=CloudShelf.journal(c,owner);
        String raw=journal.getString("resume:"+CloudShelf.id(b.id),null);
        if(raw==null) return null;
        try {
            ResumeTrail trail=new ResumeTrail(c,owner,b,journal,raw,store,preview);
            return trail.valid(c,b,journal)?trail:null;
        } catch(IOException | JSONException unavailable) { return null; }
    }

    private ResumeTrail(Context c,String owner,Book b,SharedPreferences journal,String raw,
                        Books store,ProgressPreview preview)
            throws IOException,JSONException {
        this.owner=owner;
        this.raw=raw;
        url=b.id;
        id=CloudShelf.id(url);
        row=c.getSharedPreferences("books-v1",0).getString(url,null);
        seen=journal.getString("seen:"+id,null);
        dirty=journal.getString("dirty:"+id,null);
        JSONObject pair=new JSONObject(raw);
        JSONObject received=pair.getJSONObject("received"),previous=pair.optJSONObject("previous");
        List<String> names=store.chapters(b);
        here=new Passage(c,preview,b,names,null,offset(c,b));
        boolean atReceived=same(here.anchor,received);
        back=previous!=null && (same(here.anchor,previous) || pair.optBoolean("back") && !atReceived);
        boolean continued=pair.optBoolean("continued");
        heading=back?"已回到本机":atReceived && !continued?"上次同步":"当前进度";
        title=here.title;
        text=here.text;
        quote=here.nearby;
        JSONObject destination=back?received:previous;
        Passage target=null;
        if(destination!=null) {
            try { target=new Passage(c,preview,b,names,destination,0); }
            catch(IOException missing) { /* Do not initiate a download from the details panel. */ }
        }
        other=target;
        otherTitle=destination==null?"":!back?"同步前的本机位置":continued?"刚才读到":"上次同步";
        otherText=other==null?"原章节已变更或未缓存，暂时无法切换":
                other.title+(other.text.isEmpty()?"":"\n"+other.text);
        button=other==null?"":!back?"回到本机位置":continued?"回到刚才":"切回同步位置";
    }

    private boolean valid(Context c,Book b,SharedPreferences journal) throws JSONException {
        DavAccount a=DavAccount.get(c);
        return owner.equals(a.id) && a.library && !Sync.active(url) && !journal.getBoolean("hidden:"+id,false)
                && seen!=null && seen.equals(journal.getString("seen:"+id,null))
                && Objects.equals(dirty,journal.getString("dirty:"+id,null))
                && raw.equals(journal.getString("resume:"+id,null))
                && row!=null && row.equals(c.getSharedPreferences("books-v1",0).getString(url,null))
                && b.chapter==here.chapter && b.percent==here.percent && offset(c,b)==here.offset
                && !ProgressChoice.conflicts(journal).has(id) && CloudShelf.pending(c,b)==null;
    }

    // Re-resolve both passages on the freshly projected edition, including a
    // changed catalogue or an evicted chapter. Never rely on a stale ordinal.
    boolean restore(Context c,Book b) {
        if(other==null || b==null || !url.equals(b.id)) return false;
        ResumeTrail fresh=details(c,owner,b).trail();
        if(fresh==null || fresh.other==null || !same(here.anchor,fresh.here.anchor)
                || !same(other.anchor,fresh.other.anchor)) return false;
        SharedPreferences journal=CloudShelf.journal(c,owner);
        try {
            JSONObject pair=new JSONObject(raw);
            if(back) pair.put("previous",here.anchor);
            else {
                if(!same(here.anchor,pair.getJSONObject("received"))) pair.put("continued",true);
                pair.put("received",here.anchor);
            }
            pair.put("back",!back);
            Books store=new Books(c);
            synchronized(Sync.class) {
                if(Thread.currentThread().isInterrupted() || !valid(c,b,journal)) return false;
                SharedPreferences.Editor edit=journal.edit().putString("resume:"+id,pair.toString());
                Sync.stage(journal,edit,b,other.chapter,other.offset,other.percent==100,true);
                if(!store.resume(b,other.chapter,other.offset,other.percent,-1)) return false;
                edit.apply();
                return true;
            }
        } catch(JSONException unavailable) { return false; }
    }
}
