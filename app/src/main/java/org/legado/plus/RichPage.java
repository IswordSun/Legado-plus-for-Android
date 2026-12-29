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
import android.text.style.LineHeightSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.view.View;
import android.widget.TextView;
import java.util.BitSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Convert the native document's UTF-8 ranges once, without changing the persisted source. */
final class RichPage {
    interface Actions {
        void note(String text);
        void retryPictures(RichPage view);
        void link(int spine,String fragment);
    }
    final ReaderSlice slice;
    final int sectionStart,sectionEnd;
    final SpannableStringBuilder content;
    final boolean full;
    final String heading;
    CharSequence displayedText(android.content.Context context,boolean simplified) throws java.io.IOException {
        if(!simplified || full) return content;
        android.text.SpannableString copy=new android.text.SpannableString(
                Lexicon.readerText(context,content.toString()));
        android.text.TextUtils.copySpansFrom(content,0,content.length(),Object.class,copy,0);
        return copy;
    }
    private final TxtPosition p;
    private final java.util.ArrayList<Illustration> pictures=new java.util.ArrayList<>();
    private boolean fetching;
    private interface Range { void add(JSONObject row,int start,int end); }

    RichPage(TxtPosition p,JSONObject data,int at,String title,int screen,int viewport,int inset,float em,
             ReaderImages media,Actions actions,ChapterStops.Section part,OnlineArt.Image[] paths) {
        this(p,data,at,title,screen,viewport,inset,em,media,actions,part,paths,null);
    }

    RichPage(TxtPosition p,JSONObject data,int at,String title,int screen,int viewport,int inset,float em,
             ReaderImages media,Actions actions,ChapterStops.Section part,OnlineArt.Image[] paths,ReadingStyle style) {
        this.p=p;
        // An inline link can name a chapter in the middle of a paragraph.
        // Keep the same display window when approaching that paragraph from either side.
        int section=part.slot(at),left=section,right=section+1;
        while(left>0 && p.body.charAt(part.points[left]-1)!='\n') left--;
        while(right<part.points.length && p.body.charAt(part.points[right]-1)!='\n') right++;
        int begin=left==0?0:part.points[left],end=part.next(right-1);
        sectionStart=begin;
        sectionEnd=end;
        slice=new ReaderSlice(p,data,at,begin,end,style!=null && style.skipBlank());
        content=new SpannableStringBuilder(slice.text);
        full=(data.optBoolean("fixed") || slice.text.trim().equals("\ufffc")) &&
                data.optJSONArray("images")!=null &&
                data.optJSONArray("images").length()==1 &&
                (data.optJSONArray("notes")==null || data.optJSONArray("notes").length()==0);
        int width=Math.max(1,full?screen:screen-2*inset);
        int available=Math.round(viewport*.88f);
        if(!full && media!=null && style!=null) {
            float density=media.density();
            available=Math.min(available,viewport-style.verticalInset(true,viewport,density)
                    -style.verticalInset(false,viewport,density)
                    -Math.round((style.line()+style.paragraph())*density+em*.4f));
        }
        int height=Math.max(1,full?viewport-1:available);
        boolean[] topHeading={false};
        BitSet reserved=!full && style!=null && style.indent()?new BitSet():null;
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
            if(reserved!=null && (kind!=0 || alignment==0 || alignment==2 || indent>1)) reserved.set(a,b);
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
        for(ReaderSlice.Illustration item:slice.illustrations) {
            int pos=item.position();
            Illustration slot=new Illustration(item.index(),width,height,em);
            OnlineArt.Image stored=paths[slot.index];
            slot.limited=stored.limited();
            slot.stale=data.optBoolean("canRefresh");
            if(stored.ready())
                slot.image=media.new Picture(stored.path(),width,height,false,false);
            pictures.add(slot);
            span(slot,pos,pos+1);
            span(new Target(()->{if(slot.image==null && !slot.limited && !slot.stale) actions.retryPictures(this);},true),pos,pos+1);
        }
        ranges(data,"images",(row,a,b)->{
            if(content.getSpans(a,b,Badge.class).length!=0) return;
            if(reserved!=null) reserved.set(a,b);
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
        if(!full && style!=null && (style.indent() || style.paragraph()!=0 || style.line()!=0)) {
            int gap=media==null?style.px(style.paragraph(),em):Math.round(style.paragraph()*media.density());
            int line=media==null?style.px(style.line(),em):Math.round(style.line()*media.density());
            paragraphs(reserved,Math.min(width/2,Math.round(2*em)),line,gap,name,title);
        }
    }

    /** Only actual paragraph endings receive extra space, not wrapped lines
     * or the temporary breaks inserted around an online illustration. */
    static final class Spacing implements LineHeightSpan {
        final BitSet endings=new BitSet();
        private final int line,paragraph;
        Spacing(int line,int paragraph) { this.line=line;this.paragraph=paragraph; }
        int after(CharSequence text,int end) {
            if(end<=0 || end>=text.length()) return 0;
            return endings.get(end)?paragraph:line;
        }
        @Override public void chooseHeight(CharSequence text,int start,int end,int spanStartY,int lineTop,
                                           Paint.FontMetricsInt fm) {
            // Android already adds the line extra. Only adjust at a real
            // paragraph boundary, never accumulate metrics across soft wraps.
            if(!endings.get(end)) return;
            int pixels=paragraph-line;
            fm.descent+=pixels;
            fm.bottom+=pixels;
        }
    }

    static Spacing spacing(CharSequence text) {
        if(!(text instanceof Spanned styled)) return null;
        Spacing[] spans=styled.getSpans(0,text.length(),Spacing.class);
        return spans.length==0?null:spans[0];
    }

    private void paragraphs(BitSet reserved,int margin,int line,int gap,String heading,String title) {
        String text=slice.text;
        Spacing spacing=gap>0 || line>0?new Spacing(line,gap):null;
        int run=-1;
        for(int a=0,next;a<text.length();a=next) {
            int stop=text.indexOf('\n',a);
            if(stop<0) stop=text.length();
            next=Math.min(text.length(),stop+1);
            int first=a;
            while(first<stop && (Character.isWhitespace(text.charAt(first)) ||
                    Character.isSpaceChar(text.charAt(first)))) first++;
            boolean words=first<stop && text.charAt(first)!='\ufffc';
            if(spacing!=null && words && next<text.length()) {
                int newline=slice.raw(stop);
                if(newline<p.body.length() && p.body.charAt(newline)=='\n' &&
                        slice.rawEnd(next)==newline+1) spacing.endings.set(next);
            }
            if(reserved==null) continue;
            boolean indent=words && first==a && !reserved.get(a);
            if(indent) {
                int raw=slice.raw(a);
                indent=(raw==0 || p.body.charAt(raw-1)=='\n') &&
                        !(stop-a==heading.length() && text.startsWith(heading,a)) &&
                        !(stop-a==title.length() && text.startsWith(title,a));
            }
            // One paragraph span can cover many consecutive paragraphs.
            // Never insert spaces into the string or shift an existing span.
            if(indent && run<0) run=a;
            if(!indent && run>=0) {
                span(new LeadingMarginSpan.Standard(margin,0),run,a);
                run=-1;
            }
        }
        if(run>=0) span(new LeadingMarginSpan.Standard(margin,0),run,text.length());
        if(spacing!=null && !text.isEmpty()) span(spacing,0,text.length());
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
            int a=slice.offset(from),b=slice.endOffset(to);
            if(a<b) apply.add(row,a,b);
        }
    }

    private void span(Object span,int start,int end) {
        content.setSpan(span,start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    // Replace a missing illustration in place. The span and every character
    // offset survive the transition, including an active text selection.
    private final class Illustration extends ReplacementSpan implements ReaderImages.Illustrated {
        final int index,width,height,line;
        ReaderImages.Picture image;
        @Override public ReaderImages.Picture picture() { return image; }
        boolean limited,stale;
        Illustration(int index,int width,int height,float em) {
            this.index=index;this.width=width;this.height=height;line=Math.round(em*1.8f);
        }
        @Override public int getSize(Paint ink,CharSequence text,int a,int b,Paint.FontMetricsInt fm) {
            if(image!=null) return image.getSize(ink,text,a,b,fm);
            if(fm!=null) {fm.top=fm.ascent=-line;fm.bottom=fm.descent=0;}
            return width;
        }
        @Override public void draw(Canvas canvas,CharSequence text,int a,int b,float x,int top,
                                   int y,int bottom,Paint ink) {
            if(image!=null) {image.attached=this;image.draw(canvas,text,a,b,x,top,y,bottom,ink);return;}
            Paint label=new Paint(ink);
            label.setColor(Page.SOFT);
            canvas.drawRoundRect(x,y-line,x+width,y,8,8,label);
            label.setTextSize(Math.min(line*.44f,width/12f));
            label.setColor(Page.GREEN);
            label.setTextAlign(Paint.Align.CENTER);
            String status=limited?"插图超出大小限制":stale?"点顶部「补图」重新检查":
                    fetching?"正在加载插图…":"插图未加载 · 点击重试";
            canvas.drawText(status,
                    x+width/2f,y-line/2f-(label.ascent()+label.descent())/2f,label);
        }
    }

    boolean beginDownload() {
        if(fetching) return false;
        for(Illustration slot:pictures) if(slot.image==null && !slot.limited) {
            fetching=true;
            return true;
        }
        return false;
    }

    // Called on the artwork thread. Return an update for the UI thread only.
    Runnable preparePicture(ReaderImages media,int index,OnlineArt.Image file,TextView prose) {
        for(Illustration slot:pictures) if(slot.index==index) {
            ReaderImages.Picture loaded=file.ready()?
                    media.new Picture(file.path(),slot.width,slot.height,false,false):null;
            return ()->{
                if(slot.image!=null) return;
                slot.image=loaded;
                if(loaded!=null) {
                    loaded.attached=slot;
                    media.pictureChanged();
                }
                slot.limited=file.limited();
                redraw(slot,prose);
            };
        }
        return null;
    }

    void endDownload(TextView prose) {
        fetching=false;
        for(Illustration slot:pictures) if(slot.image==null) redraw(slot,prose);
    }

    private void redraw(Illustration slot,TextView prose) {
        if(!(prose.getText() instanceof android.text.Spannable text)) return;
        int a=text.getSpanStart(slot),b=text.getSpanEnd(slot);
        if(a<0 || b<=a) return;
        int flags=text.getSpanFlags(slot);
        text.removeSpan(slot);
        text.setSpan(slot,a,b,flags);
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
            else if((flags&12)==8 && android.os.Build.VERSION.SDK_INT>=28 && base!=null)
                paint.setTypeface(Typeface.create(base,400,(style&Typeface.ITALIC)!=0));
            else if((flags&14)!=0) paint.setTypeface(Typeface.create(base,style));
            if((flags&1)!=0) paint.baselineShift+=Math.round(paint.ascent()*.36f);
            if((flags&32)!=0) paint.baselineShift-=Math.round(paint.ascent()*.22f);
            if(scale!=1) paint.setTextSize(paint.getTextSize()*scale);
        }
        @Override public void updateDrawState(TextPaint paint) {
            updateMeasureState(paint);
            if((flags&16)!=0) {
                int value=Page.night?Math.max(155,225-gray/2):gray;
                paint.setColor(Color.rgb(value,value,value));
            }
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
            ink.setColor(circle?Page.WHITE:Page.GREEN);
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

    // The pager checks links before interpreting the same tap as a turn.
    static boolean activate(TextView view,float x,float y) {
        Layout l=view.getLayout();
        if(l==null || y<0 || y>=l.getHeight() || !(view.getText() instanceof Spanned s)) return false;
        int line=l.getLineForVertical((int)y),from=l.getLineStart(line),to=l.getLineEnd(line);
        for(Target t:s.getSpans(from,to,Target.class)) {
            int a=Math.max(from,s.getSpanStart(t)),b=Math.min(to,s.getSpanEnd(t));
            if(b<=a) continue;
            float left=l.getPrimaryHorizontal(a),right=b==to?l.getLineRight(line):l.getPrimaryHorizontal(b);
            float pad=t.note?view.getTextSize()*.28f:0;
            if(x>=Math.min(left,right)-pad && x<=Math.max(left,right)+pad) {
                view.post(()->t.onClick(view));
                return true;
            }
        }
        return false;
    }
}
