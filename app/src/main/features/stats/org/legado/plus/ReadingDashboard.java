// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.json.JSONException;
import org.json.JSONObject;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;

import static org.legado.plus.Page.*;

/** Uses a single local + peer snapshot. Never writes displayed totals back to WebDAV. */
final class ReadingDashboard {
    private static final String[] WEEK={"一","二","三","四","五","六","日"};
    private final int[] shades={SOFT,AppAppearance.mix(SOFT,GREEN,.22f),
            AppAppearance.mix(SOFT,GREEN,.48f),AppAppearance.mix(SOFT,GREEN,.75f),GREEN};
    private final Page p;
    private final LinearLayout screen;
    private final int pad;
    private ScrollView scroll;
    private Summary summary;
    private int section,range,period,selectedDay=-1,selectedBar=-1,generation,scrollY;

    ReadingDashboard(Page page, Bundle state) {
        p=page;
        screen=p.column();
        pad=p.dp(p.getResources().getConfiguration().screenWidthDp<360?12:18);
        if(state!=null) {
            section=state.getInt("section");
            range=state.getInt("range");
            period=state.getInt("period");
            selectedDay=state.getInt("day",-1);
            selectedBar=state.getInt("bar",-1);
            scrollY=state.getInt("scroll");
        }
    }

    Bundle save() {
        Bundle state=new Bundle();
        state.putInt("section",section);
        state.putInt("range",range);
        state.putInt("period",period);
        state.putInt("day",selectedDay);
        state.putInt("bar",selectedBar);
        state.putInt("scroll",scroll==null?scrollY:scroll.getScrollY());
        return state;
    }

    void show(LinearLayout root, Executor io) {
        if(screen.getParent()==null) {
            root.removeAllViews();
            root.addView(screen,FULL,FULL);
            LinearLayout top=p.row();
            top.setPadding(p.dp(8),p.dp(5),pad,p.dp(5));
            p.tool(top,"back","返回我的",p::onBackPressed);
            top.addView(p.line("阅读统计",22,INK,true));
            screen.addView(top,FULL,AUTO);
            LinearLayout tabs=switcher(new String[]{"概览","阅读排行"},section,i->{
                section=i;
                render(0);
            });
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(FULL,AUTO);
            params.setMargins(pad,p.dp(6),pad,p.dp(2));
            screen.addView(tabs,params);
            scroll=new ScrollView(p);
            p.add(screen,scroll,FULL,0,1);
            scroll.addView(p.label("正在读取统计…",15,SUB,false));
        }
        int request=++generation;
        io.execute(()->{
            Summary result;
            try { result=new Summary(ReadingStats.combined(p.getApplicationContext())); }
            catch(Exception unavailable) { result=null; }
            Summary fresh=result;
            p.runOnUiThread(()->{
                if(request!=generation || screen.getParent()!=root || p.isDestroyed() || p.isFinishing()) return;
                int y=summary==null?scrollY:scroll.getScrollY();
                if(summary!=null && fresh!=null && !summary.today.equals(fresh.today)) {
                    selectedDay=selectedBar=-1;
                }
                summary=fresh;
                render(y);
            });
        });
    }

    private void render(int y) {
        scroll.removeAllViews();
        LinearLayout body=p.column();
        body.setPadding(pad,p.dp(14),pad,p.dp(24));
        scroll.addView(body,FULL,AUTO);
        if(summary==null) body.addView(p.label("暂时无法读取统计，请稍后重试",15,SUB,false));
        else if(section==0) overview(body);
        else ranking(body);
        scroll.post(()->{ if(body.getParent()==scroll) scroll.scrollTo(0,y); });
    }

    private LinearLayout switcher(String[] titles,int active,IntConsumer select) {
        LinearLayout group=p.row();
        group.setBackground(p.fill(SOFT,15));
        int inset=p.dp(3);
        group.setPadding(inset,inset,inset,inset);
        for(int i=0;i<titles.length;i++) {
            int index=i;
            TextView t=p.label(titles[i],15,GREEN,true);
            t.setGravity(Gravity.CENTER);
            t.setMinHeight(p.dp(46));
            p.action(t,titles[i],()->{
                if(t.isSelected()) return;
                highlight(group,index);
                select.accept(index);
            });
            p.add(group,t,0,AUTO,1);
        }
        highlight(group,active);
        return group;
    }

    private void highlight(LinearLayout group,int index) {
        for(int i=0;i<group.getChildCount();i++) {
            TextView t=(TextView)group.getChildAt(i);
            t.setSelected(i==index);
            t.setTextColor(i==index?WHITE:GREEN);
            t.setBackground(i==index?p.fill(GREEN,12):null);
        }
    }

    private LinearLayout card(LinearLayout body,int color) {
        LinearLayout block=p.column();
        block.setBackground(p.fill(color,18));
        int margin=p.dp(15);
        block.setPadding(margin,margin,margin,margin);
        body.addView(block,FULL,AUTO);
        return block;
    }

    static String duration(long seconds) {
        long hours=seconds/3600,minutes=seconds/60%60;
        if(hours>0) return hours+" 小时"+(minutes>0?" "+minutes+" 分钟":"");
        if(minutes>0 || seconds==0) return minutes+" 分钟";
        return seconds+" 秒";
    }

    private void overview(LinearLayout body) {
        LinearLayout hero=card(body,GREEN),today=p.row();
        p.add(today,p.label("今日阅读",15,WHITE,true),0,AUTO,1);
        LocalDate d=summary.today;
        today.addView(p.label(d.getMonthValue()+"月"+d.getDayOfMonth()+"日 · 周"+WEEK[d.getDayOfWeek().getValue()-1],13,SOFT,false));
        hero.addView(today);
        p.gap(hero,6);
        hero.addView(p.label(duration(summary.day(d)),30,WHITE,true));
        p.gap(hero,14);
        View divider=new View(p);
        divider.setBackgroundColor(0x47ffffff);
        hero.addView(divider,FULL,p.dp(1));
        String[] titles={"本周","本月","今年","累计"};
        int columns=p.getResources().getConfiguration().screenWidthDp>=540?4:2;
        for(int i=0;i<4;i+=columns) {
            p.gap(hero,12);
            LinearLayout row=p.row();
            for(int j=i;j<i+columns;j++) {
                LinearLayout cell=p.column();
                cell.addView(p.label(titles[j],13,SOFT,false));
                p.gap(cell,2);
                cell.addView(p.label(duration(summary.totals[j]),16,WHITE,true));
                p.add(row,cell,0,AUTO,1);
            }
            hero.addView(row,FULL,AUTO);
        }
        p.gap(body,14);
        LinearLayout heat=card(body,WHITE);
        heat.addView(p.label("近半年阅读热力图",17,INK,true));
        p.gap(heat,10);
        new Plot(true).attach(heat);
        p.gap(body,14);
        LinearLayout chart=card(body,WHITE);
        chart.addView(p.label("阅读时长分布",17,INK,true));
        p.gap(chart,12);
        LinearLayout bars=p.column();
        chart.addView(switcher(new String[]{"周","月","年","累计"},range,index->{
            range=index;
            selectedBar=-1;
            bars.removeAllViews();
            new Plot(false).attach(bars);
        }));
        chart.addView(bars,FULL,AUTO);
        new Plot(false).attach(bars);
    }

    private void ranking(LinearLayout body) {
        LinearLayout card=card(body,WHITE);
        card.addView(p.label("单本阅读时长 TOP 10",17,INK,true));
        p.gap(card,12);
        LinearLayout list=p.column();
        card.addView(switcher(new String[]{"近期","全部"},period,index->{
            period=index;
            list.removeAllViews();
            rankRows(list);
        }));
        card.addView(list,FULL,AUTO);
        rankRows(list);
    }

    private void rankRows(LinearLayout list) {
        List<Rank> rows=period==0?summary.recent:summary.all;
        p.gap(list,14);
        if(rows.isEmpty()) {
            list.addView(p.label(period==0?"近期暂无单本阅读记录":"暂无单本阅读记录",15,SUB,false));
            return;
        }
        long longest=rows.get(0).seconds;
        for(int i=0;i<rows.size();i++) {
            Rank rank=rows.get(i);
            String time=duration(rank.seconds);
            LinearLayout row=p.row();
            TextView number=p.label(String.valueOf(i+1),15,i<3?GREEN:SUB,true);
            number.setGravity(Gravity.CENTER);
            number.setBackground(p.fill(i<3?SOFT:PAPER,9));
            row.addView(number,p.dp(30),p.dp(30));
            p.gap(row,10);
            LinearLayout item=p.column(),header=p.row();
            TextView title=p.label(rank.title,15,INK,true);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            p.add(header,title,0,AUTO,1);
            p.gap(header,6);
            header.addView(p.label(time,13,GREEN,true));
            item.addView(header,FULL,AUTO);
            p.gap(item,7);
            LinearLayout track=p.row();
            track.setBackground(p.fill(SOFT,4));
            track.setWeightSum(1);
            View bar=new View(p);
            bar.setBackground(p.fill(i==0?GREEN:shades[3],4));
            p.add(track,bar,0,FULL,(float)rank.seconds/longest);
            item.addView(track,FULL,p.dp(7));
            p.add(row,item,0,AUTO,1);
            row.setContentDescription("第"+(i+1)+"名，"+rank.title+"，"+time);
            row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
            list.addView(row,FULL,AUTO);
            if(i<rows.size()-1) p.gap(list,19);
        }
    }

    private static final class Rank {
        final String id,title;
        final long seconds;
        Rank(String id,String title,long seconds) { this.id=id; this.title=title; this.seconds=seconds; }
    }

    /** Same Monday weeks, trailing six calendar months and five year buckets as Kindle. */
    private static final class Summary {
        final LocalDate today=LocalDate.now(),first=today.minusMonths(6);
        final long[] totals=new long[4];
        final long[][] series={new long[7],new long[today.lengthOfMonth()],new long[12],new long[5]};
        final List<Rank> recent=new ArrayList<>(),all=new ArrayList<>();
        final JSONObject days;
        final long[] heat=new long[(int)ChronoUnit.DAYS.between(first,today)+1];
        final int offset=first.getDayOfWeek().getValue()-1;
        final int columns=(heat.length+offset+6)/7;
        String earliest="99991231";

        long day(LocalDate d) { return days.optLong(d.format(DateTimeFormatter.BASIC_ISO_DATE)); }

        Summary(JSONObject ledger) throws JSONException {
            days=ledger.getJSONObject("days");
            for(Iterator<String> keys=days.keys();keys.hasNext();) {
                String key=keys.next();
                if(key.compareTo(earliest)<0) earliest=key;
            }
            for(int i=0;i<heat.length;i++) heat[i]=day(first.plusDays(i));
            for(int i=0;i<today.getDayOfWeek().getValue();i++) {
                LocalDate date=today.minusDays(i);
                long value=day(date);
                series[0][date.getDayOfWeek().getValue()-1]=value;
                totals[0]+=value;
            }
            for(LocalDate d=today.withDayOfYear(1);!d.isAfter(today);d=d.plusDays(1)) {
                long value=day(d);
                series[2][d.getMonthValue()-1]+=value;
                if(d.getMonth()==today.getMonth()) {
                    series[1][d.getDayOfMonth()-1]=value;
                    totals[1]+=value;
                }
            }
            JSONObject years=ledger.getJSONObject("years");
            for(int i=0;i<5;i++) series[3][i]=years.optLong(String.valueOf(today.getYear()-4+i));
            totals[2]=series[3][4];
            totals[3]=ledger.getLong("total");
            JSONObject books=ledger.getJSONObject("books");
            String start=today.minusDays(29).format(DateTimeFormatter.BASIC_ISO_DATE);
            String end=today.format(DateTimeFormatter.BASIC_ISO_DATE);
            for(Iterator<String> keys=books.keys();keys.hasNext();) {
                String id=keys.next();
                JSONObject item=books.getJSONObject(id),daily=item.getJSONObject("days");
                String title=item.getString("title");
                if(title.isEmpty()) title="未命名书籍";
                long seconds=0;
                for(Iterator<String> dates=daily.keys();dates.hasNext();) {
                    String key=dates.next();
                    if(key.compareTo(start)>=0 && key.compareTo(end)<=0) seconds+=daily.getLong(key);
                }
                keep(recent,new Rank(id,title,seconds));
                keep(all,new Rank(id,title,item.getLong("seconds")));
            }
        }

        private static final Comparator<Rank> ORDER=Comparator.comparingLong((Rank r)->r.seconds).reversed()
                .thenComparing(r->r.title).thenComparing(r->r.id);

        private static void keep(List<Rank> list,Rank rank) {
            if(rank.seconds<=0) return;
            int i=0;
            while(i<list.size() && ORDER.compare(list.get(i),rank)<0) i++;
            if(i==10) return;
            list.add(i,rank);
            if(list.size()>10) list.remove(10);
        }
    }

    /** Direct taps and the two large adjacent controls select the same accessible detail. */
    private final class Plot extends View {
        private final boolean heat;
        private final long[] values;
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextView detail;
        private final Glyph prev,next;
        private final int top=p.dp(24),left=p.dp(20);
        private int selected,hit;
        private boolean peak;
        private float pitch;

        Plot(boolean calendar) {
            super(p);
            heat=calendar;
            values=heat?summary.heat:summary.series[range];
            selected=heat?selectedDay:selectedBar;
            if(selected<0 || selected>=values.length) {
                selected=heat?values.length-1:0;
                if(!heat) {
                    peak=true;
                    for(int i=1;i<values.length;i++) if(values[i]>values[selected]) selected=i;
                }
            }
            prev=new Glyph(p,"back",GREEN,20);
            next=new Glyph(p,"next",GREEN,20);
            p.action(prev,heat?"前一天":"上一项",()->choose(selected-1));
            p.action(next,heat?"后一天":"下一项",()->choose(selected+1));
            detail=p.label("",13,GREEN,true);
            detail.setGravity(Gravity.CENTER);
            detail.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            update();
        }

        void attach(LinearLayout parent) {
            parent.addView(this,FULL,AUTO);
            if(heat) {
                LinearLayout legend=p.row();
                legend.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
                String[] names={"0","<10","10–29","30–59","60+"};
                for(int i=0;i<5;i++) {
                    if(i>0) p.gap(legend,7);
                    View swatch=new View(p);
                    swatch.setBackground(p.fill(shades[i],2));
                    legend.addView(swatch,p.dp(9),p.dp(9));
                    p.gap(legend,3);
                    legend.addView(p.label(names[i],11,SUB,false));
                }
                p.gap(legend,4);
                legend.addView(p.label("分钟",11,SUB,false));
                parent.addView(legend,FULL,AUTO);
            }
            LinearLayout row=p.row();
            row.addView(prev,p.dp(48),p.dp(48));
            p.add(row,detail,0,AUTO,1);
            row.addView(next,p.dp(48),p.dp(48));
            parent.addView(row,FULL,AUTO);
        }

        private String title(int i) {
            switch(range) {
                case 0: return "周"+WEEK[i];
                case 1: return (i+1)+"日";
                case 2: return (i+1)+"月";
                default: return String.valueOf(summary.today.getYear()-4+i);
            }
        }

        private void update() {
            prev.setEnabled(selected>0);
            next.setEnabled(selected<values.length-1);
            prev.setAlpha(prev.isEnabled()?1:.25f);
            next.setAlpha(next.isEnabled()?1:.25f);
            long seconds=values[selected];
            if(heat) {
                LocalDate d=summary.first.plusDays(selected);
                boolean known=d.format(DateTimeFormatter.BASIC_ISO_DATE).compareTo(summary.earliest)>=0;
                detail.setText(d.getYear()+"年"+d.getMonthValue()+"月"+d.getDayOfMonth()+"日 · "+(known?duration(seconds):"暂无记录"));
            } else detail.setText(peak && seconds==0?"暂无阅读记录":
                    title(selected)+(peak?"阅读最久":"")+" · "+duration(seconds));
            invalidate();
        }

        private void choose(int index) {
            if(index<0 || index>=values.length) return;
            selected=index;
            peak=false;
            if(heat) selectedDay=index; else selectedBar=index;
            update();
        }

        @Override protected void onMeasure(int w,int h) {
            int width=MeasureSpec.getSize(w);
            pitch=(float)(width-left)/summary.columns;
            setMeasuredDimension(width,heat?top+Math.round(7*pitch)+p.dp(10):p.dp(183));
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if(e.getActionMasked()==MotionEvent.ACTION_UP) {
                if(heat) {
                    if(e.getX()<left || e.getY()<top || e.getY()>=top+7*pitch) return true;
                    hit=(int)((e.getX()-left)/pitch)*7+(int)((e.getY()-top)/pitch)-summary.offset;
                } else {
                    if(e.getX()<axis) return true;
                    hit=(int)((e.getX()-axis)*values.length/(getWidth()-axis));
                }
                performClick();
            }
            return true;
        }
        @Override public boolean performClick() {
            super.performClick();
            choose(hit);
            return true;
        }

        @Override protected void onDraw(Canvas canvas) {
            paint.setTextSize(p.dp(11));
            if(heat) calendar(canvas); else bars(canvas);
        }

        private void label(Canvas c,String title,float x,float y) {
            paint.setColor(SUB);
            c.drawText(title,x,y,paint);
        }

        private void calendar(Canvas canvas) {
            float gap=Math.max(1,pitch*.10f),radius=pitch*.18f;
            int last=-4;
            for(int row=0;row<7;row+=2)
                label(canvas,WEEK[row],0,top+(row+.5f)*pitch+p.dp(4));
            for(int i=0;i<summary.columns*7;i++) {
                int col=i/7,index=i-summary.offset;
                float x=left+col*pitch,y=top+i%7*pitch;
                boolean active=index>=0 && index<values.length;
                if(active) {
                    LocalDate d=summary.first.plusDays(index);
                    // A short leading partial month must not hide the next full month.
                    boolean firstLabel=index==0 && (summary.offset+d.lengthOfMonth()-d.getDayOfMonth()+1)/7>=4;
                    if((firstLabel || d.getDayOfMonth()==1) && col-last>=4) {
                        String name=d.getMonthValue()+"月";
                        label(canvas,name,Math.min(x,getWidth()-paint.measureText(name)),top-p.dp(6));
                        last=col;
                    }
                }
                long value=active?values[index]:0;
                int level=value>=3600?4:value>=1800?3:value>=600?2:value>0?1:0;
                paint.setColor(active?shades[level]:PAPER);
                canvas.drawRoundRect(x+gap,y+gap,x+pitch-gap,y+pitch-gap,radius,radius,paint);
                if(index==selected) {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(p.dp(1.5f));
                    paint.setColor(ORANGE);
                    canvas.drawRoundRect(x+gap,y+gap,x+pitch-gap,y+pitch-gap,radius,radius,paint);
                    paint.setStyle(Paint.Style.FILL);
                }
            }
        }

        private float axis;
        private void bars(Canvas canvas) {
            long max=0;
            for(long value:values) max=Math.max(max,value);
            long step=max/3+(max%3>0?1:0);
            int unit=step>=3600?3600:step>=60||step==0?60:1;
            long tick=Math.max(1,(step+unit-1)/unit);
            String suffix=unit==3600?"h":unit==60?"m":"s";
            axis=Math.min(getWidth()/3f,paint.measureText(3*tick+suffix)+p.dp(9));
            int bottom=getHeight()-p.dp(26),height=bottom-top;
            for(int i=0;i<=3;i++) {
                float y=bottom-height*i/3f;
                label(canvas,i==0?"0":i*tick+suffix,0,y+p.dp(4));
                paint.setColor(LINE);
                paint.setStrokeWidth(p.dp(1));
                canvas.drawLine(axis,y,getWidth(),y,paint);
            }
            float width=(getWidth()-axis)/values.length;
            float half=Math.min(p.dp(16),width*.33f);
            float right=0;
            for(int i=0;i<values.length;i++) {
                float x=axis+(i+.5f)*width;
                if(values[i]>0) {
                    float h=Math.max(p.dp(2),(float)(values[i]/(3.0*tick*unit)*height));
                    paint.setColor(i==selected?GREEN:shades[2]);
                    canvas.drawRoundRect(x-half,bottom-h,x+half,bottom,p.dp(3),p.dp(3),paint);
                }
                if(range==1 && i!=0 && (i+1)%5!=0) continue;
                String name=range==0?WEEK[i]:range==3?title(i):String.valueOf(i+1);
                float text=paint.measureText(name);
                float start=Math.min(x-text/2,getWidth()-text);
                if(start>=right) {
                    label(canvas,name,start,bottom+p.dp(19));
                    right=start+text+p.dp(2);
                }
            }
        }
    }
}
