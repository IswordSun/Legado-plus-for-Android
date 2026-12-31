// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Pattern;

/** Positions always refer to the original document order, even when filters change. */
final class VolumeSelection {
    static final String ALL_KINDS="全部类型", ALL_FORMATS="全部格式";
    private static final String NUMBER="[0-9０-９零〇一二三四五六七八九十百千两兩]+";
    private static final Pattern EXTRA=Pattern.compile("(?i)番外|外[传傳]|特[别別]篇|附[录錄]|(?:^|[^a-z])(?:extra|special)(?![a-z])");
    private static final Pattern SERIAL=numbered("[话話回]","ch(?:apter)?|ep(?:isode)?");
    private static final Pattern VOLUME=numbered("[卷巻册冊]","vol(?:ume)?");
    private static Pattern numbered(String unit,String english) {
        return Pattern.compile("(?i)"+NUMBER+"\\s*(?:"+unit+")|(?:"+unit+"|(?<![a-z])(?:"+english+"))[\\s._-]*"+NUMBER);
    }
    static String kind(String text) {
        if(EXTRA.matcher(text).find()) return "番外";
        if(SERIAL.matcher(text).find() || text.contains("单话") || text.contains("單話")) return "单话";
        if(VOLUME.matcher(text).find() || text.contains("单行本") || text.contains("單行本")) return "单行本";
        return "其他";
    }

    private record Row(String kind,String format,boolean local) {}
    private final ArrayList<Row> rows=new ArrayList<>();
    final LinkedHashSet<String> kinds=new LinkedHashSet<>(), formats=new LinkedHashSet<>();
    private final BitSet chosen=new BitSet(), visible=new BitSet(), missing=new BitSet();
    private final int capacity;

    VolumeSelection(int capacity) { this.capacity=capacity; }

    void add(String label,String file,boolean local) {
        String type=kind(label);
        if(type.equals("其他")) type=kind(file);
        int dot=file.lastIndexOf('.');
        String format=dot<0?"未知格式":file.substring(dot+1).toUpperCase(Locale.ROOT);
        kinds.add(type);
        formats.add(format);
        rows.add(new Row(type,format,local));
    }

    void filter(String type,String format) {
        visible.clear();
        missing.clear();
        for(int i=0;i<rows.size();i++) {
            Row row=rows.get(i);
            if(!ALL_KINDS.equals(type) && !type.equals(row.kind)) continue;
            if(!ALL_FORMATS.equals(format) && !format.equals(row.format)) continue;
            visible.set(i);
            if(!row.local) missing.set(i);
        }
    }

    int size() { return rows.size(); }
    int shown() { return visible.cardinality(); }
    int total() { return chosen.cardinality(); }
    boolean visible(int i) { return visible.get(i); }
    boolean chosen(int i) { return chosen.get(i); }
    int selectedHere() {
        BitSet here=(BitSet)chosen.clone();
        here.and(visible);
        return here.cardinality();
    }

    boolean select(int i,boolean value) {
        if(!visible.get(i) || value && !chosen.get(i) && total()>=capacity) return false;
        chosen.set(i,value);
        return true;
    }

    // Never displace an earlier selection hidden by another filter.
    private int room() { return capacity-total()+selectedHere(); }
    boolean canToggle() { return shown()>0 && room()>0; }
    private boolean missingOnly() { return !missing.isEmpty() && missing.cardinality()<shown(); }
    private boolean complete() {
        if(selectedHere()==0) return false;
        if(!missingOnly()) return selectedHere()==Math.min(room(),shown());
        BitSet here=(BitSet)chosen.clone();
        here.and(visible);
        here.andNot(missing);
        return here.isEmpty() && selectedHere()==Math.min(room(),missing.cardinality());
    }

    String action() {
        if(complete()) return shown()==size()?"清空":"清空当前";
        if(room()==0) return "已选满";
        if(missingOnly()) return "只选未下载";
        if(room()<shown()) return "补选至 "+room()+" 卷";
        if(missing.isEmpty() && shown()>0) return "全选重下";
        return shown()==size()?"全选":"全选当前";
    }

    void toggle() {
        if(complete()) { chosen.andNot(visible); return; }
        BitSet targets=missingOnly()?missing:visible;
        if(missingOnly()) chosen.andNot(visible);
        for(int i=targets.nextSetBit(0);i>=0 && total()<capacity;i=targets.nextSetBit(i+1))
            chosen.set(i);
    }
}
