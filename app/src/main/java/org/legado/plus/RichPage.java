// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.AlignmentSpan;
import android.text.style.ClickableSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;

/** Convert the native document's UTF-8 ranges once, without changing the persisted source. */
final class RichPage {
    interface Actions {
        void note(String text);
        void link(int spine,String fragment);
    }
    final ReaderSlice slice;
    final SpannableStringBuilder content;
    final boolean full;
    final String heading;
    private final TxtPosition p;
    private interface Range { void add(JSONObject row,int start,int end); }

    RichPage(TxtPosition p,JSONObject data,int at,String title,int screen,int viewport,int inset,float em,
             ReaderImages media,Actions actions,ChapterStops.Section part) {
        this.p=p;
        int slot=part.slot(at);
        int begin=slot==0?0:part.points[slot], end=part.next(slot);
        if(begin>0 && p.body.charAt(begin-1)!='\n') begin=0;
        if(end>0 && p.body.charAt(end-1)!='\n') end=-1;
        slice=new ReaderSlice(p,data,at,begin,end);
        content=new SpannableStringBuilder(slice.text);
        full=(data.optBoolean("fixed") || slice.text.trim().equals("\ufffc")) &&
                data.optJSONArray("images")!=null &&
                data.optJSONArray("images").length()==1 &&
                (data.optJSONArray("notes")==null || data.optJSONArray("notes").length()==0);
        int width=Math.max(1,full?screen:screen-2*inset);
        int height=Math.max(1,full?viewport-1:Math.round(viewport*.88f));
        boolean[] topHeading={false};
        ranges(data,"blocks",(row,a,b)->{
            int kind=row.optInt("kind"),level=row.optInt("level"),scale=row.optInt("scale");
            int alignment=row.optInt("align",-1);
            if(kind==1) {
                if(a==0 || (a<80 && slice.text.substring(0,a).trim().isEmpty())) topHeading[0]=true;
                if(scale==0) scale=level<=1?1500:level==2?1300:1150;
            } else if(kind==4 && scale==0) scale=850;
            int flags=kind==1 || row.optInt("weight")>=2 ? 4 : 0;
            if(flags!=0 || scale>0 && scale!=1000 || kind==2)
                span(new Format(flags,kind==1?3:kind==2?4:0,scale,0),a,b);
            if(alignment==2 || (alignment==0 && (kind==1 || kind==4 || scale!=0)))
                span(new AlignmentSpan.Standard(alignment==2?Layout.Alignment.ALIGN_OPPOSITE:
                        Layout.Alignment.ALIGN_CENTER),a,b);
            int indent=row.optInt("indent");
            if(indent>1 && (a!=0 || slice.previous<0))
                span(new LeadingMarginSpan.Standard(Math.min(width/2,Math.round((indent-1)*em/1000f)),0),a,b);
        });
        ReaderFonts fonts=data.has("fonts")?new ReaderFonts(data):null;
        ranges(data,"styles",(row,a,b)->span(new Format(row.optInt("flags"),row.optInt("family"),
                row.optInt("scale"),row.optInt("gray"),fonts),a,b));
        ranges(data,"notes",(row,a,b)->{
            String text=row.optString("text","");
            if(text.isEmpty()) return;
            span(new Badge(row.optString("label",slice.text.substring(a,b)),em),a,b);
            span(new Target(()->actions.note(text),true),a,b);
        });
        ranges(data,"images",(row,a,b)->{
            if(content.getSpans(a,b,Badge.class).length!=0) return;
            boolean inline=!full && ((a>0 && slice.text.charAt(a-1)!='\n') ||
                    (b<slice.text.length() && slice.text.charAt(b)!='\n'));
            span(media.new Picture(row,width,height,full,inline),a,b);
        });
        ranges(data,"links",(row,a,b)->{
            if(content.getSpans(a,b,Badge.class).length!=0) return;
            int spine=row.optInt("spine",-1);
            String fragment=row.optString("fragment","");
            if(spine>=0) span(new Target(()->actions.link(spine,fragment),false),a,b);
        });
        JSONObject opening=data.optJSONObject("chapterOpening");
        String name=begin>0?"":opening==null?title:opening.optString("title",title);
        boolean separateOpening=opening!=null && !opening.optString("title").isEmpty()
                && !slice.text.startsWith(name);
        if(name.isEmpty()) name=title;
        String number=opening==null?"":opening.optString("number","");
        if(!number.isEmpty() && !name.startsWith(number)) name=number+"　"+name;
        heading=full || begin>0 || slice.previous>=0 || topHeading[0] && !separateOpening ||
                slice.text.startsWith(name+"\n") ? "" : name;
    }

    static int anchor(JSONObject data,TxtPosition page,String fragment) {
        if(fragment.isEmpty()) return 0;
        String id=fragment.startsWith("#")?fragment.substring(1):fragment;
        JSONArray anchors=data.optJSONArray("anchors");
        for(int i=0;anchors!=null && i<anchors.length();i++) {
            JSONObject row=anchors.optJSONObject(i);
            if(row!=null && id.equals(row.optString("id"))) return page.offset(row.optInt("start",-1));
        }
        return -1;
    }

    private void ranges(JSONObject data,String name,Range apply) {
        JSONArray rows=data.optJSONArray(name);
        for(int i=0;rows!=null && i<rows.length();i++) {
            JSONObject row=rows.optJSONObject(i);
            if(row==null) continue;
            int from=p.offset(row.optInt("start",-1)),to=p.offset(row.optInt("end",-1));
            if(from<0 || to<=from) continue;
            int a=slice.offset(from),b=slice.offset(to);
            if(a<b) apply.add(row,a,b);
        }
    }

    private void span(Object span,int start,int end) {
        content.setSpan(span,start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private static final class Format extends MetricAffectingSpan {
        private final int flags,family,gray;
        private final float scale;
        private final Typeface regular,bold;
        Format(int flags,int family,int scale,int gray) {
            this(flags,family,scale,gray,null);
        }
        Format(int flags,int family,int scale,int gray,ReaderFonts fonts) {
            this.flags=flags;
            this.family=family;
            this.scale=scale<=0?1:Math.max(.5f,Math.min(2.4f,scale/1000f));
            this.gray=Math.max(0,Math.min(155,gray));
            // A heading may supply bold implicitly. Resolve the two possible
            // weights here so measurement and drawing always use the same file.
            int style=(flags&2)!=0?Typeface.ITALIC:Typeface.NORMAL;
            regular=fonts==null || (flags&4)!=0?null:fonts.face(family,style);
            bold=fonts==null || (flags&8)!=0?null:fonts.face(family,style|Typeface.BOLD);
        }
        @Override public void updateMeasureState(TextPaint paint) {
            Typeface base=paint.getTypeface();
            int style=base==null?0:base.getStyle();
            if((flags&8)!=0) style&=~Typeface.BOLD;
            if((flags&4)!=0) style|=Typeface.BOLD;
            if((flags&2)!=0) style|=Typeface.ITALIC;
            String face=switch(family) {
                case 1,2,9 -> "sans-serif";
                case 3,5,7 -> "serif";
                case 4 -> "monospace";
                case 6,8 -> "cursive";
                default -> null;
            };
            Typeface custom=(style&Typeface.BOLD)!=0?bold:regular;
            if(custom!=null) {
                paint.setTypeface(custom);
                if((style&Typeface.BOLD)!=0 && !custom.isBold()) paint.setFakeBoldText(true);
                if((style&Typeface.ITALIC)!=0 && !custom.isItalic()) paint.setTextSkewX(-.23f);
            } else if(face!=null) paint.setTypeface(Typeface.create(face,style));
            else if((flags&14)!=0) paint.setTypeface(Typeface.create(base,style));
            if((flags&1)!=0) paint.baselineShift+=Math.round(paint.ascent()*.36f);
            if((flags&32)!=0) paint.baselineShift-=Math.round(paint.ascent()*.22f);
            if(scale!=1) paint.setTextSize(paint.getTextSize()*scale);
        }
        @Override public void updateDrawState(TextPaint paint) {
            updateMeasureState(paint);
            if((flags&16)!=0) paint.setColor(Color.rgb(gray,gray,gray));
            if((flags&64)!=0) paint.setUnderlineText(true);
            if((flags&128)!=0) paint.setStrikeThruText(true);
        }
    }

    private static final class Badge extends ReplacementSpan {
        private final String label;
        private final float size;
        private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
        Badge(String label,float em) {
            String digits=label.replaceAll("[^0-9０-９]","");
            this.label=digits.isEmpty() || digits.length()>4?"注":digits;
            size=em;
            ink.setTextAlign(Paint.Align.CENTER);
            ink.setTypeface(Typeface.DEFAULT_BOLD);
            ink.setTextSize(.72f*size);
        }
        @Override public int getSize(Paint p,CharSequence text,int from,int to,Paint.FontMetricsInt fm) {
            if(fm!=null) {
                fm.top=fm.ascent=Math.round(-.95f*size);
                fm.bottom=fm.descent=Math.round(.22f*size);
            }
            return Math.round(Math.max(size,ink.measureText(label)+size*.36f)+size*.25f);
        }
        @Override public void draw(Canvas c,CharSequence s,int a,int b,float x,int top,int y,int bottom,Paint p) {
            float w=getSize(p,s,a,b,null),cx=x+w/2f,cy=y-.36f*size;
            boolean circle="注".equals(label);
            ink.setColor(Page.GREEN);
            if(circle) c.drawCircle(cx,cy,.5f*size,ink);
            else {
                ink.setStyle(Paint.Style.STROKE);
                ink.setStrokeWidth(.065f*size);
                c.drawRoundRect(x+size*.14f,cy-size*.5f,x+w-size*.14f,cy+size*.5f,size*.18f,size*.18f,ink);
                ink.setStyle(Paint.Style.FILL);
            }
            ink.setColor(circle?Color.WHITE:Page.GREEN);
            c.drawText(label,cx,cy-(ink.ascent()+ink.descent())/2f,ink);
        }
    }

    private static final class Target extends ClickableSpan {
        private final Runnable action;
        private final boolean note;
        Target(Runnable action,boolean note) {this.action=action;this.note=note;}
        @Override public void onClick(View widget) {action.run();}
        @Override public void updateDrawState(TextPaint p) {
            if(!note) {p.setColor(Page.GREEN);p.setUnderlineText(true);}
        }
    }

    // Leave TextView's selectable movement method in place. A long press selects
    // text and a drag scrolls. Only a short tap inside an actual link activates it.
    static void enableTaps(TextView view) {
        int slop=ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
        view.setOnTouchListener(new View.OnTouchListener() {
            private float x,y;
            private boolean armed;
            @Override public boolean onTouch(View v,MotionEvent event) {
                float px=event.getX(),py=event.getY();
                switch(event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        x=px;y=py;armed=!view.hasSelection();break;
                    case MotionEvent.ACTION_MOVE:
                        if(Math.abs(px-x)>slop || Math.abs(py-y)>slop) armed=false;
                        break;
                    case MotionEvent.ACTION_UP:
                        if(armed && event.getEventTime()-event.getDownTime()<ViewConfiguration.getLongPressTimeout())
                            activate(view,px+view.getScrollX()-view.getTotalPaddingLeft(),
                                    py+view.getScrollY()-view.getTotalPaddingTop());
                        armed=false;break;
                    default: armed=false;
                }
                return false;
            }
        });
    }

    private static void activate(TextView view,float x,float y) {
        Layout l=view.getLayout();
        if(l==null || y<0 || y>=l.getHeight() || !(view.getText() instanceof Spanned s)) return;
        int line=l.getLineForVertical((int)y),from=l.getLineStart(line),to=l.getLineEnd(line);
        for(Target t:s.getSpans(from,to,Target.class)) {
            int a=Math.max(from,s.getSpanStart(t)),b=Math.min(to,s.getSpanEnd(t));
            if(b<=a) continue;
            float left=l.getPrimaryHorizontal(a),right=b==to?l.getLineRight(line):l.getPrimaryHorizontal(b);
            float pad=t.note?view.getTextSize()*.28f:0;
            if(x>=Math.min(left,right)-pad && x<=Math.max(left,right)+pad) {
                view.post(()->t.onClick(view));
                break;
            }
        }
    }
}
