// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import static org.legado.plus.Page.*;
import java.util.*;
import org.json.JSONArray;

/** Evaluate only declarative review capabilities, in batches on the catalog I/O thread. */
final class SourceReviews {
    static final int PARAGRAPH=1, CHAPTER=2;

    // Flags in bits 0..1 are usable rules. Keep unimplemented declarations in
    // separate bits so a catalog label can never enable a reader request.
    private static final int PENDING_SHIFT=2;

    static int labels(int flags) {
        return (flags | flags >> PENDING_SHIFT) & (PARAGRAPH | CHAPTER);
    }
    static boolean pending(int flags) {
        return (flags >> PENDING_SHIFT)!=0;
    }

    static final class Badges extends LinearLayout {
        private final TextView paragraph,chapter;
        Badges(Page page) {
            super(page);
            paragraph=make(page);
            chapter=make(page);
        }
        private TextView make(Page page) {
            TextView v=page.line("",11,GREEN,true);
            v.setGravity(Gravity.CENTER);
            v.setPadding(page.dp(6),page.dp(2),page.dp(6),page.dp(2));
            v.setBackground(page.fill(SOFT,6));
            LayoutParams params=new LayoutParams(AUTO,AUTO);
            params.rightMargin=page.dp(5);
            addView(v,params);
            return v;
        }
        void bind(int flags) {
            setVisibility(flags==0?GONE:VISIBLE);
            bind(paragraph,flags,PARAGRAPH,"段评");
            bind(chapter,flags,CHAPTER,"章评");
        }
        private void bind(TextView v,int flags,int bit,String name) {
            boolean ready=(flags&bit)!=0;
            v.setVisibility((labels(flags)&bit)!=0?View.VISIBLE:View.GONE);
            v.setText(ready?name:name+"待适配");
            v.setTextColor(ready?GREEN:SUB);
        }
    }

    static Map<String,Integer> collect(Context context,Collection<SourceRule> rules) {
        Map<String,Integer> flags=new HashMap<>();
        List<String> urls=new ArrayList<>();
        StringBuilder batch=new StringBuilder("[");
        for(SourceRule rule:rules) {
            String entry;
            try { entry=rule.reviewSpec(context,false); }
            catch(java.io.IOException unavailable) { continue; }
            if(entry==null) continue;
            if(!urls.isEmpty() && batch.length()+entry.length()>512*1024) {
                read(context,batch,urls,flags);
                urls.clear();
                batch.setLength(1);
            }
            if(!urls.isEmpty()) batch.append(',');
            batch.append(entry);
            urls.add(rule.item.url);
        }
        if(!urls.isEmpty()) read(context,batch,urls,flags);
        return Collections.unmodifiableMap(flags);
    }

    private static void read(Context c,StringBuilder batch,List<String> urls,Map<String,Integer> result) {
        try {
            org.json.JSONObject data=OnlineParser.parse(c,"reviewFlags",batch.append(']').toString(),"","");
            JSONArray rows=data.getJSONArray("flags"),pending=data.optJSONArray("pending");
            if(rows.length()!=urls.size()) return;
            for(int i=0;i<rows.length();i++) {
                JSONArray names=rows.getJSONArray(i);
                int flags=0;
                for(int j=0;j<names.length();j++) {
                    switch(names.getString(j)) {
                        case "paragraphReview": flags|=PARAGRAPH;break;
                        case "chapterReview": flags|=CHAPTER;break;
                    }
                }
                if(pending!=null && pending.length()==rows.length()) {
                    int declared=pending.optInt(i,0)&(PARAGRAPH|CHAPTER);
                    flags|=(declared&~flags)<<PENDING_SHIFT;
                }
                if(flags!=0) result.put(urls.get(i),flags);
            }
        } catch(java.io.IOException | org.json.JSONException unavailable) {
            // Opening, repairing and removing a rule must still work without its optional badges.
        }
    }
}
