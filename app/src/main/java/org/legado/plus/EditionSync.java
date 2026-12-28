// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.content.SharedPreferences;
import java.util.*;
import java.util.regex.Pattern;
import org.json.*;

/** Version choices are per DAV account. The v1 library still owns each
 * binding, its name, reading position and annotations independently. */
final class EditionSync {
    static final String DOMAIN="shelf_editions_v1";
    static final String REV="edition-revision:";
    private static final String CLOUD="cloud://", MEMBER="edition:"+CLOUD;
    private static final Pattern ID=Pattern.compile("[0-9a-f]{32}");
    private static final long MAX=9_007_199_254_740_991L;
    private static final int LIMIT=256;
    private final SharedPreferences journal;
    private final Map<String,Family> before;

    EditionSync(SharedPreferences journal) {
        this.journal=journal;
        before=local(journal);
    }

    // Called under the journal lock. A prior local-only association predates
    // revisions and always starts at one, regardless of its number of editions.
    static SharedPreferences.Editor choose(SharedPreferences p,String root,String id) throws Online.Problem {
        long previous=p.getLong(REV+root,p.contains("chosen:"+root)?1L:0L);
        if(previous>=MAX) throw new Online.Problem("换源记录版本号已达上限");
        if(!p.contains("edition:"+id)) {
            int count=0;
            for(Map.Entry<String,?> entry:p.getAll().entrySet())
                if(entry.getKey().startsWith(MEMBER) && root.equals(entry.getValue()) && ++count>=LIMIT)
                    throw new Online.Problem("一本书最多关联 256 个版本");
        }
        return p.edit().putString("edition:"+root,root).putString("edition:"+id,root)
                .putString("chosen:"+root,id).putLong(REV+root,previous+1);
    }

    private static void check(boolean ok) throws JSONException {
        if(!ok) throw new JSONException("invalid shelf edition");
    }

    private record Family(long revision,String selected,SortedSet<String> members) {
        Family merge(Family other) throws JSONException {
            if(other==null || equals(other)) return this;
            SortedSet<String> union=new TreeSet<>(members);
            union.addAll(other.members);
            check(union.size()<=LIMIT);
            Family winner=revision>other.revision || revision==other.revision &&
                    selected.compareTo(other.selected)>0?this:other;
            return new Family(winner.revision,winner.selected,union);
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("revision",revision).put("selected",selected)
                    .put("members",new JSONArray(members));
        }

        // Validate a declared association; matching metadata alone never creates one.
        void validate(String root,JSONObject books) throws JSONException {
            check(revision>=1 && revision<=MAX && members.size()>=2 && members.size()<=LIMIT &&
                    members.contains(root) && members.contains(selected));
            String title=null,author=null;
            for(String id:members) {
                JSONObject book=books.getJSONObject(id);
                check(ID.matcher(id).matches() && !"local-book".equals(book.getJSONObject("binding").getString("source"))
                        && book.get("name") instanceof String && book.get("author") instanceof String);
                String name=ChapterMatch.key(book.getString("name")),writer=ChapterMatch.key(book.getString("author"));
                if(title==null) { title=name; author=writer; }
                check(!name.isEmpty() && title.equals(name) && author.equals(writer));
            }
        }
    }

    private static Map<String,Family> local(SharedPreferences p) {
        Map<String,?> all=p.getAll();
        Map<String,SortedSet<String>> groups=new HashMap<>();
        for(Map.Entry<String,?> item:all.entrySet()) {
            if(item.getKey().startsWith(MEMBER) && item.getValue() instanceof String root && root.startsWith(CLOUD)) {
                groups.computeIfAbsent(root,k->new TreeSet<>()).add(item.getKey().substring(MEMBER.length()));
            }
        }
        Map<String,Family> result=new HashMap<>();
        for(var entry:groups.entrySet()) {
            String root=entry.getKey();
            if(!(all.get("chosen:"+root) instanceof String selected) || !selected.startsWith(CLOUD)) continue;
            long revision=all.get(REV+root) instanceof Long n?n:1;
            result.put(root.substring(CLOUD.length()),new Family(revision,selected.substring(CLOUD.length()),entry.getValue()));
        }
        return result;
    }

    private static Map<String,Family> decode(JSONObject doc,JSONObject books) throws JSONException {
        Map<String,Family> rows=new HashMap<>();
        for(Iterator<String> keys=doc.keys();keys.hasNext();) {
            String root=keys.next();
            JSONObject row=doc.getJSONObject(root);
            Object revision=row.get("revision");
            check(row.length()==3 && (revision instanceof Integer || revision instanceof Long)
                    && row.get("selected") instanceof String);
            JSONArray list=row.getJSONArray("members");
            check(list.length()>=2 && list.length()<=LIMIT);
            SortedSet<String> members=new TreeSet<>();
            for(int i=0;i<list.length();i++) {
                check(list.get(i) instanceof String);
                String id=list.getString(i);
                check(i==0 || id.compareTo(members.last())>0);
                members.add(id);
            }
            Family family=new Family(row.getLong("revision"),row.getString("selected"),members);
            family.validate(root,books);
            rows.put(root,family);
        }
        disjoint(rows);
        return rows;
    }

    private static void disjoint(Map<String,Family> groups) throws JSONException {
        Set<String> seen=new HashSet<>();
        for(Family group:groups.values()) for(String id:group.members) check(seen.add(id));
    }

    // Two devices may have switched A -> B and B -> A independently. Neither
    // root owns that decision. Freeze both families on both sides, including
    // same-root rows whose union would pull in a contested member.
    private Set<String> conflicts(Map<String,Family> remote,Map<String,Family> live) {
        Set<String> blocked=new HashSet<>();
        if(remote.isEmpty() || before.isEmpty() && live.isEmpty()) return blocked;
        Map<String,String> owners=new HashMap<>();
        for(var row:remote.entrySet())
            for(String member:row.getValue().members) owners.put(member,row.getKey());
        for(var snapshot:Arrays.asList(before,live)) {
            for(var row:snapshot.entrySet()) {
                String root=row.getKey();
                for(String member:row.getValue().members) {
                    String owner=owners.get(member);
                    if(owner!=null && !owner.equals(root)) {
                        blocked.add(root);
                        blocked.add(owner);
                    }
                }
            }
        }
        return blocked;
    }

    private boolean publish(JSONObject doc,JSONObject books) throws JSONException {
        Map<String,Family> remote=decode(doc,books);
        // Recompute after every GET, including ETag retries.
        Set<String> blocked=conflicts(remote,local(journal));
        boolean changed=false;
        for(var entry:before.entrySet()) {
            String root=entry.getKey();
            if(blocked.contains(root)) continue;
            Family here=entry.getValue();
            // A new local switch can precede publication of the corresponding
            // book (e.g. a pending addition on another sync pass).
            if(!here.members.stream().allMatch(books::has)) continue;
            here.validate(root,books);
            Family old=remote.get(root);
            Family merged=here.merge(old);
            if(!merged.equals(old)) {
                remote.put(root,merged);
                doc.put(root,merged.json());
                changed=true;
            }
        }
        disjoint(remote);
        return changed;
    }

    void exchange(Dav dav,JSONObject books) throws Exception {
        int online=0;
        for(Iterator<String> keys=books.keys();keys.hasNext() && online<2;)
            if(!"local-book".equals(books.getJSONObject(keys.next()).getJSONObject("binding").getString("source")))
                online++;
        if(online<2) return;
        JSONObject doc=dav.sync(DOMAIN,"{}",value->publish(value,books));
        Map<String,Family> remote=decode(doc,books);
        if(remote.isEmpty()) return;
        // Do not hold the journal lock during HTTP. An explicit choice made
        // meanwhile is causally newer, even if the server had a higher clock.
        synchronized(journal) {
            Map<String,Family> current=local(journal);
            // A new root may have been chosen while the PUT was in flight.
            Set<String> blocked=conflicts(remote,current);
            Map<String,Family> merged=new HashMap<>(current);
            for(var entry:remote.entrySet()) {
                String root=entry.getKey();
                if(blocked.contains(root)) continue;
                Family here=current.get(root), next=entry.getValue().merge(here);
                if(here!=null && !here.equals(before.get(root)) && !here.selected.equals(next.selected)) {
                    check(next.revision<MAX);
                    next=new Family(next.revision+1,here.selected,next.members);
                }
                merged.put(root,next);
            }
            disjoint(merged);
            SharedPreferences.Editor update=journal.edit();
            for(String root:remote.keySet()) {
                if(blocked.contains(root)) continue;
                Family next=merged.get(root);
                String key=CLOUD+root;
                if(next.equals(current.get(root)) && journal.contains(REV+key)) continue;
                for(String id:next.members) update.putString(MEMBER+id,key);
                update.putLong(REV+key,next.revision).putString("chosen:"+key,CLOUD+next.selected);
            }
            update.apply();
            // Report a partial sync only after persisting unrelated choices.
            if(!blocked.isEmpty()) throw new Dav.Problem("部分书籍的换源关联冲突，已保留各自的选择");
        }
    }
}
