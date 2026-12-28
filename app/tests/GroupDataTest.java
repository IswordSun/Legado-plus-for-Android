// SPDX-License-Identifier: AGPL-3.0-only
// Host test for the ordering and merge contract in Kindle's shelf_groups.rs.
package org.legado.plus;

import java.util.Set;
import org.legado.plus.GroupData.Change;

public final class GroupDataTest {
    private static final String A="a".repeat(32), B="b".repeat(32), TRIAL="device-"+"c".repeat(32);

    private static void check(boolean value,String reason) {
        if(!value) throw new AssertionError(reason);
    }
    private static void reject(Runnable edit,String reason) {
        try { edit.run(); }
        catch(IllegalArgumentException expected) { return; }
        throw new AssertionError("Accepted "+reason);
    }
    private static String create(GroupData data,String name,String... books) {
        return data.edit("create",null,name,false,Set.of(books));
    }
    private static GroupData copy(GroupData data) {
        GroupData out=new GroupData();
        out.merge(data,false);
        return out;
    }

    private static void ordering() {
        // Rust's Option<String> orders None below any Some. U+10000 follows U+E000,
        // whereas Java String.compareTo would sort its leading surrogate first.
        String[] names={null,"卷","卷一","卷\ue000","卷𐀀","卷𐀀一","卷😀"};
        for(int i=0;i<names.length;i++) for(int j=0;j<names.length;j++) {
            Change<String> old=new Change<>(7,names[i]);
            check(new Change<>(7,names[j]).wins(old)==(j>i),"name tie "+i+"/"+j);
            check(new Change<>(8,names[j]).wins(old),"newer name or deletion");
            check(!new Change<>(6,names[j]).wins(old),"stale name or deletion");
        }
        Change<Boolean> yes=new Change<>(2,true), no=new Change<>(2,false);
        check(yes.wins(no) && !no.wins(yes) && !yes.wins(yes) && !no.wins(no),"flag ties");
        check(new Change<>(3,false).wins(yes) && !new Change<>(1,true).wins(no),"revision before flag");
    }

    private static void offline() {
        GroupData a=new GroupData();
        String one=create(a,"随笔",A,B);
        String two=create(a,"旅行");
        GroupData b=copy(a);
        a.edit("rename",one,"纪实",false,Set.of());
        a.edit("set_group_pinned",one,null,true,Set.of());
        b.edit("move_to_group",two,null,false,Set.of(B));
        b.edit("set_pinned",null,null,true,Set.of(B));
        check(a.contains(one,B) && b.contains(two,B) && !b.pinned(one),"independent snapshots");
        check(a.merge(b,true) && b.merge(a,true),"both peers contribute");
        for(GroupData data:new GroupData[]{a,b}) {
            check("纪实".equals(data.groups.get(one).value),"rename preserved original identity");
            check(data.contains(one,A) && !data.contains(one,B) && data.contains(two,B),"offline move");
            check(data.pinned(one) && data.pinned(B) && !data.pinned(A),"independent pins");
        }
        check(!a.merge(b,true) && !b.merge(a,true),"repeat exchange");
        a.edit("delete",one,null,false,Set.of());
        b.edit("rename",one,"山川",false,Set.of());
        check(a.merge(b,true) && !b.merge(a,true) && a.active(one),"rename wins same-revision deletion");
        a.edit("set_group_pinned",one,null,false,Set.of());
        a.edit("delete",one,null,false,Set.of());
        check(!a.merge(b,true) && b.merge(a,true),"later deletion wins stale rename");
        check(!b.active(one) && !b.contains(one,A) && b.count()==1,"deleted group hidden");
        check(!b.pinned(one) && b.pinned(B) && b.contains(two,B),"independent book survives");
        reject(()->b.edit("rename",one,"复活",false,Set.of()),"rename on deleted group");
        String again=create(b,"山川");
        check(!again.equals(one) && !b.contains(again,A),"new group must not inherit stale members");
    }

    private static void moves() {
        GroupData data=new GroupData();
        String one=create(data,"诗集",A,B), two=create(data,"古典");
        data.edit("set_membership",two,null,true,Set.of(A));
        check(data.contains(one,A) && data.contains(two,A),"legacy multi-group membership");
        GroupData before=copy(data);
        String three=create(data,"选读",A,B);
        long rev=data.groups.get(three).revision;
        check(rev==4,"next revision includes membership rows");
        for(String group:Set.of(one,two,three)) {
            Change<Boolean> row=data.members.get(group).get(A);
            check(row.revision==rev && row.value==group.equals(three),"one revision for entire move");
        }
        check(data.contains(three,B) && !data.contains(one,B),"second selected book moved");
        check(!data.merge(before,true),"stale positive memberships must not return");
        data.edit("set_pinned",null,null,true,Set.of(A,B));
        data.edit("move_to_group",null,null,false,Set.of(A));
        check(!data.contains(three,A) && data.contains(three,B) && data.pinned(A),"return just A to shelf");
        check(data.members.get(three).get(A).revision==rev+2,"next revision includes pins");
    }

    private static void privateBooks() {
        GroupData phone=new GroupData(), remote=new GroupData();
        String group=create(phone,"混合",TRIAL,A);
        phone.edit("set_pinned",null,null,true,Set.of(TRIAL,A));
        phone.edit("set_group_pinned",group,null,true,Set.of());
        check(remote.merge(phone,true),"send shared data");
        check(remote.members.get(group).keySet().equals(Set.of(A)),"private member leaked");
        check(remote.pins.keySet().equals(Set.of(group,A)),"private pin leaked");
        phone.edit("move_to_group",null,null,false,Set.of(TRIAL));
        phone.edit("set_pinned",null,null,false,Set.of(TRIAL));
        check(!remote.merge(phone,true),"private edits caused upload");
        GroupData local=copy(phone);
        check(local.members.get(group).containsKey(TRIAL) && local.pins.containsKey(TRIAL),"local snapshot lost trial");
    }

    private static void bounds() {
        check(GroupData.id(A) && !GroupData.id(A.toUpperCase()) && !GroupData.id(A+"0"),"book ID format");
        check(GroupData.bookKey(TRIAL,true) && !GroupData.bookKey(TRIAL,false)
                && !GroupData.bookKey(TRIAL.substring(1),true),"private ID boundary");
        for(String limit:Set.of("a".repeat(96),"山".repeat(32),"🌙".repeat(24))) {
            check(GroupData.validName(limit) && !GroupData.validName(limit+"a"),"96 UTF-8 byte limit");
        }
        for(String invalid:Set.of("","\u3000空","空\u00a0","换\n行","控\u0080制","\ud800","\udc00"))
            check(!GroupData.validName(invalid),"invalid name "+invalid);
        GroupData data=new GroupData();
        String group=create(data,"\u0085 书房\u3000");
        check("书房".equals(data.groups.get(group).value) && GroupData.id(group),"trim and generated ID");
        reject(()->create(data," 书房 "),"duplicate trimmed name");
        reject(()->data.edit("move_to_group",group,null,false,Set.of()),"empty move");
        reject(()->data.edit("set_pinned",null,null,true,Set.of("bad")),"bad book key");
        for(int i=1;i<63;i++) create(data,"组"+i);
        reject(()->create(data,"超额"),"64th active group");
        GroupData peer=new GroupData();
        create(peer,"另一台");
        reject(()->copy(data).merge(peer,true),"merge over 63 groups");
        data.edit("delete",group,null,false,Set.of());
        check(data.merge(peer,true) && data.count()==63,"tombstone counted as active");
        data.pins.put(A,new Change<>(Long.MAX_VALUE,false));
        reject(()->data.edit("set_pinned",null,null,true,Set.of(A)),"revision overflow");
    }

    public static void main(String[] args) {
        ordering();
        offline();
        moves();
        privateBooks();
        bounds();
        System.out.println("GroupData merge, conflict ordering, moves, deletion, sample privacy and bounds passed");
    }
}
