// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.*;
import java.util.regex.Pattern;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Mirrors Kindle's Organization. The same revision is used for every part of a move. */
final class GroupData {
    static final String PRIVATE="device-";
    static final int MAX_GROUPS=63;
    private static final Pattern ID=Pattern.compile("[0-9a-f]{32}");
    static boolean id(String s) { return ID.matcher(s).matches(); }
    static boolean bookKey(String s,boolean local) {
        return id(s) || (local && s.startsWith(PRIVATE) && id(s.substring(PRIVATE.length())));
    }
    private static boolean space(int c) {
        return c==0x85 || Character.isSpaceChar(c) || (c>=9 && c<=13);
    }
    static String trim(String input) {
        if(input==null) return "";
        int lo=0,hi=input.length();
        while(lo<hi && space(input.charAt(lo))) lo++;
        while(lo<hi && space(input.charAt(hi-1))) hi--;
        return input.substring(lo,hi);
    }
    static boolean validName(String s) {
        if(s.isEmpty() || s.length()>96 || !trim(s).equals(s) || s.getBytes(UTF_8).length>96) return false;
        for(int i=0;i<s.length();) {
            int cp=s.codePointAt(i);
            if(Character.isISOControl(cp) || (cp>=0xd800 && cp<=0xdfff)) return false;
            i+=Character.charCount(cp);
        }
        return true;
    }
    // Rust str ordering follows Unicode scalar values, not UTF-16 code units.
    static int compareNames(String a,String b) {
        for(int i=0;i<Math.min(a.length(),b.length());) {
            int x=a.codePointAt(i), y=b.codePointAt(i);
            if(x!=y) return Integer.compare(x,y);
            i+=Character.charCount(x);
        }
        return Integer.compare(a.length(),b.length());
    }

    static final class Change<T> {
        final long revision;
        final T value;
        Change(long revision,T value) { this.revision=revision; this.value=value; }
        boolean wins(Change<T> old) {
            if(old==null || revision!=old.revision) return old==null || revision>old.revision;
            if(value==null) return false;
            if(old.value==null) return true;
            if(value instanceof Boolean) return Boolean.TRUE.equals(value) && !value.equals(old.value);
            return compareNames((String)value,(String)old.value)>0;
        }
    }
    final Map<String,Change<String>> groups=new TreeMap<>();
    final Map<String,Map<String,Change<Boolean>>> members=new TreeMap<>();
    final Map<String,Change<Boolean>> pins=new TreeMap<>();

    private static <T> boolean combine(Map<String,Change<T>> dst,Map<String,Change<T>> src,boolean shared) {
        boolean changed=false;
        for(Map.Entry<String,Change<T>> entry:src.entrySet()) {
            String id=entry.getKey();
            if(shared && id.startsWith(PRIVATE)) continue;
            if(entry.getValue().wins(dst.get(id))) {
                dst.put(id,entry.getValue());
                changed=true;
            }
        }
        return changed;
    }
    boolean merge(GroupData other,boolean shared) {
        boolean changed=combine(groups,other.groups,false);
        changed|=combine(pins,other.pins,shared);
        for(Map.Entry<String,Map<String,Change<Boolean>>> folder:other.members.entrySet()) {
            Map<String,Change<Boolean>> rows=members.get(folder.getKey());
            if(rows==null) rows=new TreeMap<>();
            if(combine(rows,folder.getValue(),shared)) {
                members.put(folder.getKey(),rows);
                changed=true;
            }
        }
        if(count()>MAX_GROUPS) throw new IllegalArgumentException("合并后分组超过 63 个，请先整理分组");
        return changed;
    }
    int count() {
        int active=0;
        for(Change<String> entry:groups.values()) if(entry.value!=null) active++;
        return active;
    }
    boolean active(String group) {
        return group!=null && groups.containsKey(group) && groups.get(group).value!=null;
    }
    private static boolean flag(Map<String,Change<Boolean>> rows,String key) {
        Change<Boolean> value=rows==null?null:rows.get(key);
        return value!=null && value.value;
    }
    boolean contains(String group,String key) { return active(group) && flag(members.get(group),key); }
    boolean pinned(String key) { return flag(pins,key); }
    // Use explicit false values so stale copies cannot restore an old pin
    // or group after the same file is imported again.
    boolean forget(Set<String> ids) {
        long revision=next();
        boolean changed=false;
        for(String id:ids) {
            if(flag(pins,id)) { pins.put(id,new Change<>(revision,false)); changed=true; }
            for(Map<String,Change<Boolean>> rows:members.values()) if(flag(rows,id)) {
                rows.put(id,new Change<>(revision,false));
                changed=true;
            }
        }
        return changed;
    }
    private long next() {
        long revision=0;
        for(Change<?> row:groups.values()) revision=Math.max(revision,row.revision);
        for(Change<?> row:pins.values()) revision=Math.max(revision,row.revision);
        for(Map<String,Change<Boolean>> rows:members.values())
            for(Change<?> row:rows.values()) revision=Math.max(revision,row.revision);
        if(revision==Long.MAX_VALUE) throw new IllegalArgumentException("分组修订号已达上限");
        return revision+1;
    }
    private void requireGroup(String group) {
        if(!active(group)) throw new IllegalArgumentException("分组已变更，请返回书架重试");
    }
    private void requireName(String name,String except) {
        if(!validName(name)) throw new IllegalArgumentException("请输入有效分组名，最多 96 字节（约 32 个汉字）");
        for(String id:groups.keySet()) if(!id.equals(except) && name.equals(groups.get(id).value))
            throw new IllegalArgumentException("已有同名分组");
    }

    // The caller edits an unpublished copy. A failed multi-selection is never made visible.
    String edit(String action,String group,String name,boolean enabled,Set<String> books) {
        long rev=next();
        name=trim(name);
        if(!action.equals("create") && !action.equals("set_pinned")
                && !(action.equals("move_to_group") && group==null)) requireGroup(group);
        switch(action) {
        case "set_group_pinned":
            pins.put(group,new Change<>(rev,enabled));
            return group;
        case "rename":
            requireName(name,group);
            groups.put(group,new Change<>(rev,name));
            return group;
        case "delete":
            groups.put(group,new Change<>(rev,null));
            return "";
        case "create":
            requireName(name,null);
            if(count()>=MAX_GROUPS) throw new IllegalArgumentException("最多可建 63 个分组");
            group=UUID.randomUUID().toString().replace("-","");
            groups.put(group,new Change<>(rev,name));
            break;
        case "move_to_group": case "set_pinned": case "set_membership":
            if(books.isEmpty()) throw new IllegalArgumentException("请先选择书籍");
            break;
        default: throw new IllegalArgumentException("无法识别的书架操作");
        }
        for(String book:books) {
            if(!bookKey(book,true)) throw new IllegalArgumentException("书籍已变更，请重新选择");
            if(action.equals("set_pinned")) {
                pins.put(book,new Change<>(rev,enabled));
                continue;
            }
            boolean single=action.equals("set_membership");
            if(!single) for(String id:members.keySet()) {
                Map<String,Change<Boolean>> rows=members.get(id);
                if(!id.equals(group) && flag(rows,book)) rows.put(book,new Change<>(rev,false));
            }
            if(group!=null) members.computeIfAbsent(group,k->new TreeMap<>())
                    .put(book,new Change<>(rev,!single || enabled));
        }
        return group==null?"":group;
    }
}
