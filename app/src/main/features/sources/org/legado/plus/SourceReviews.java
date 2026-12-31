// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.Context;
import java.util.*;
import org.json.JSONArray;

/** Evaluate only declarative review capabilities, in batches on the catalog I/O thread. */
final class SourceReviews {
    static final int PARAGRAPH=1, CHAPTER=2;

    static Map<String,Integer> collect(Context context,Sources catalog) {
        Map<String,Integer> flags=new HashMap<>();
        List<String> urls=new ArrayList<>();
        StringBuilder batch=new StringBuilder("[");
        for(SourceRule rule:catalog.rules.values()) {
            String entry=rule.reviewSpec();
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
        return flags;
    }

    private static void read(Context c,StringBuilder batch,List<String> urls,Map<String,Integer> result) {
        try {
            JSONArray rows=OnlineParser.parse(c,"reviewFlags",batch.append(']').toString(),"","").getJSONArray("flags");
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
                if(flags!=0) result.put(urls.get(i),flags);
            }
        } catch(java.io.IOException | org.json.JSONException unavailable) {
            // Opening, repairing and removing a rule must still work without its optional badges.
        }
    }
}
