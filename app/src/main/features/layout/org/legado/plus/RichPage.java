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
        void endnote(int source,int offset,int end);
    }
    final ReaderSlice slice;
    final int sectionStart,sectionEnd;
    final SpannableStringBuilder content;
    final boolean full,vertical,viewportImage;
    final String heading;
    private boolean cellsReady;
    private final int columnRoom;
    private final float columnEm;
    CharSequence displayedText(android.content.Context context,boolean simplified) throws java.io.IOException {
        // A pagination probe can reuse a measured run without allocating a
        // replacement span for every character. Visible text always gets them.
        if(vertical && !cellsReady) {
            VerticalText.apply(content,columnRoom,columnEm,context);
            cellsReady=true;
        }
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

    record Bounds(int start,int end) {}
    // Writing directions split display windows, never TOC or sync positions.
    private static int flow(TxtPosition p,org.json.JSONArray cuts,int at) {
        int lo=0,hi=cuts==null?0:cuts.length();
        while(lo<hi) {
            int mid=(lo+hi)>>>1;
            if(p.offset(cuts.optInt(mid))<=at) lo=mid+1;
            else hi=mid;
        }
        return lo;
    }

    static boolean vertical(TxtPosition p,JSONObject data,int at) {
        if(data.optBoolean("viewportSvg")) return false;
        return data.optBoolean("verticalRl") ^ ((flow(p,data.optJSONArray("flowBreaks"),at)&1)!=0);
    }

    static Bounds bounds(TxtPosition p,ChapterStops.Section part,int at,JSONObject data) {
        // An inline link can name a chapter in the middle of a paragraph.
        // Keep the same display window when approaching that paragraph from either side.
        int section=part.slot(at),left=section,right=section+1;
        while(left>0 && p.body.charAt(part.points[left]-1)!='\n') left--;
        while(right<part.points.length && p.body.charAt(part.points[right]-1)!='\n') right++;
        int begin=left==0?0:part.points[left],end=part.next(right-1);
        org.json.JSONArray cuts=data.optJSONArray("flowBreaks");
        if(cuts!=null) {
            int i=flow(p,cuts,at);
            if(i>0) begin=Math.max(begin,p.offset(cuts.optInt(i-1)));
            if(i<cuts.length()) {
                int next=p.offset(cuts.optInt(i));
                if(end<0 || next<end) end=next;
            }
        }
        return new Bounds(begin,end);
    }

    RichPage(TxtPosition p,JSONObject data,int at,String title,int screen,int viewport,int inset,float em,
             ReaderImages media,Actions actions,ChapterStops.Section part,OnlineArt.Image[] paths,ReadingStyle style) {
        this(p,data,at,title,screen,viewport,inset,em,media,actions,bounds(p,part,at,data),paths,style,null);
    }

    RichPage(TxtPosition p,JSONObject data,int at,String title,int screen,int viewport,int inset,float em,
             ReaderImages media,Actions actions,Bounds bounds,OnlineArt.Image[] paths,ReadingStyle style,
             ReaderSlice.Window window) {
        this.p=p;
        int begin=bounds.start(),end=bounds.end();
        sectionStart=begin;
        sectionEnd=end;
        slice=window==null?new ReaderSlice(p,data,at,begin,end,style!=null && style.skipBlank()):
                new ReaderSlice(p,data,window.start(),begin,end,style.skipBlank(),window);
        content=new SpannableStringBuilder(slice.text);
        full=(data.optBoolean("fixed") || data.optBoolean("viewportSvg") || slice.text.trim().equals("\ufffc")) &&
                data.optJSONArray("images")!=null &&
                data.optJSONArray("images").length()==1 &&
                (data.optJSONArray("notes")==null || data.optJSONArray("notes").length()==0);
        viewportImage=full && data.optBoolean("viewportSvg") && !data.optBoolean("fixed");
        vertical=!full && vertical(p,data,at);
        int width=Math.max(1,full?screen:screen-2*inset);
        int inlineLimit=vertical && style!=null && media!=null?
                Math.max(1,viewport-style.verticalInset(true,viewport,media.density())
                        -style.verticalInset(false,viewport,media.density())):width;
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
            int first=indent>1 && (a!=0 || slice.previous<0)?
                    Math.min(inlineLimit/2,Math.round((indent-1)*em/1000f)):0;
            int columnInset=vertical?row.optInt("columnInset"):0;
            int columnMargin=vertical?row.optInt("columnMargin"):0;
            int columnRoom=inlineLimit-first;
            if(columnInset!=0 || columnMargin!=0) {
                // Native CSS lengths use negative thousandths of an em or pixels.
                int pad=Math.min(inlineLimit/4,columnInset<0?Math.round(-columnInset*em/1000f):columnInset);
                int margin=columnMargin<0?Math.round(-columnMargin*em/1000f):columnMargin;
                int offset=pad+Math.min(margin,Math.max(0,inlineLimit/2-pad-first));
                if(offset>0) span(new LeadingMarginSpan.Standard(offset),a,b);
                columnRoom-=offset;
            }
            if(vertical && kind==1) span(new VerticalText.Title(em,columnRoom),a,b);
            if(reserved!=null && (kind!=0 || alignment==0 || alignment==2 || indent>1 ||
                    vertical && indent==1)) reserved.set(a,b);
            if(first>0) span(new LeadingMarginSpan.Standard(first,0),a,b);
        });
        ReaderFonts fonts=data.has("fonts")?new ReaderFonts(data):null;
        ranges(data,"styles",(row,a,b)->span(new Format(row.optInt("flags"),row.optInt("family"),
                row.optInt("scale"),row.optInt("gray"),vertical?(int)row.optLong("rgb"):0,fonts),a,b));
        // A non-styling span keeps the publisher's raised digits inside the
        // same column run as their base glyph, including image characters.
        if(vertical && actions!=null) ranges(data,"endnotes",(row,a,b)->{
            int target=p.offset(row.optInt("target",-1)),limit=p.offset(row.optInt("targetEnd",-1));
            int source=p.offset(row.optInt("start",-1));
            if(source>=0 && target>source && limit>target)
                span(new Endnote(()->actions.endnote(source,target,limit)),a,b);
        });
        ranges(data,"notes",(row,a,b)->{
            String text=row.optString("text","");
            if(text.isEmpty()) return;
            span(new Badge(row.optString("label",slice.text.substring(a,b)),em,vertical),a,b);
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
        // Probes can traverse many earlier pages on a cold seek. Decode
        // seals only for the final, visible window, never for a discarded probe.
        boolean visible=window==null || window.following()>=0 || slice.next<0;
        java.util.Set<String> warmGlyphs=vertical && actions!=null && visible?new java.util.HashSet<>():null;
        // In the rotated layout, the inline axis runs from header to footer
        // and the column thickness is limited by the physical side margins.
        int columnLimit=vertical?Math.max(1,width-Math.round(em*.4f)):height;
        columnRoom=inlineLimit;
        columnEm=em;
        ranges(data,"images",(row,a,b)->{
            if(content.getSpans(a,b,Badge.class).length!=0) return;
            if(reserved!=null) reserved.set(a,b);
            boolean inline=!full && ((a>0 && slice.text.charAt(a-1)!='\n') ||
                    (b<slice.text.length() && slice.text.charAt(b)!='\n'));
            int glyph=vertical?row.optInt("glyphEm"):0;
            // A standalone figure consumes one column. Android applies paragraph
            // margins outside the span, so fit and center inside the remaining run.
            int room=inlineLimit;
            if(vertical && !inline && glyph==0) {
                for(LeadingMarginSpan margin:content.getSpans(a,b,LeadingMarginSpan.class))
                    room=Math.max(1,room-margin.getLeadingMargin(true));
            }
            ReaderImages.Picture picture=media.new Picture(row,room,columnLimit,full,
                    inline || glyph>0,vertical,em);
            if(glyph>0 && warmGlyphs!=null) picture.prepareGlyph(warmGlyphs);
            span(picture,a,b);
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
        heading=vertical || full || begin>0 || slice.previous>=0 || topHeading[0] && !separateOpening ||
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
        int after(int end) {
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

    static final class Format extends MetricAffectingSpan {
        boolean raised() { return (flags&1)!=0; }
        boolean smallText() { return scale<1 && (flags&(1|32))==0; }
        private final int flags,family,ink;
        private final float scale;
        private final Typeface regular,bold;
        Format(int flags,int family,int scale,int gray) {
            this(flags,family,scale,gray,0,null);
        }
        Format(int flags,int family,int scale,int gray,int rgb,ReaderFonts fonts) {
            this.flags=flags;
            this.family=family;
            this.scale=scale<=0?1:Math.max(.5f,Math.min(2.4f,scale/1000f));
            ink=(flags&16)==0?0:publisherInk(rgb,gray);
            // A heading may supply bold implicitly. Resolve the two possible
            // weights here so measurement and drawing always use the same file.
            int style=(flags&2)!=0?Typeface.ITALIC:Typeface.NORMAL;
            regular=fonts==null || (flags&4)!=0?null:fonts.face(family,style);
            bold=fonts==null || (flags&8)!=0?null:fonts.face(family,style|Typeface.BOLD);
        }
        // Resolve this once when composing the span. A dark-red gloss should
        // stay red at night, including punctuation joined to a smaller run.
        private static int publisherInk(int rgb,int gray) {
            if(rgb==0 || (Color.red(rgb)==Color.green(rgb) && Color.red(rgb)==Color.blue(rgb))) {
                int value=Math.max(0,Math.min(155,gray));
                if(Page.night) value=Math.max(155,225-value/2);
                return Color.rgb(value,value,value);
            }
            float paper=Color.luminance(Page.PAPER)+.05f;
            float limit=Page.night?paper*4.5f:paper/4.5f;
            float original=Color.luminance(rgb)+.05f;
            if(Page.night?original>=limit:original<=limit) return rgb;
            int target=Page.night?Color.WHITE:Color.BLACK;
            int lo=0,hi=255;
            while(hi-lo>1) {
                int mid=(lo+hi)/2;
                float level=Color.luminance(AppAppearance.mix(rgb,target,mid/255f))+.05f;
                if(Page.night?level>=limit:level<=limit) hi=mid;
                else lo=mid;
            }
            return AppAppearance.mix(rgb,target,hi/255f);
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
            if((flags&16)!=0) paint.setColor(ink);
            if((flags&64)!=0) paint.setUnderlineText(true);
            if((flags&128)!=0) paint.setStrikeThruText(true);
        }
    }

    private static final class Badge extends ReplacementSpan {
        private final String label;
        private final float size;
        private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean vertical;
        Badge(String label,float em,boolean vertical) {
            this.vertical=vertical;
            String digits=label.replaceAll("[^0-9０-９]","");
            this.label=digits.isEmpty() || digits.length()>4?"注":digits;
            size=em;
            ink.setTextAlign(Paint.Align.CENTER);
            ink.setTypeface(Typeface.DEFAULT_BOLD);
            ink.setTextSize(.72f*size);
        }
        // Android may measure and draw the same ReplacementSpan once per style
        // run (e.g. a superscript space followed by an EPUB image marker).
        // Only the first run owns the badge. Keep the full span for tap and text offsets.
        private boolean continuation(CharSequence text,int from) {
            if(!(text instanceof Spanned spans)) return false;
            int start=spans.getSpanStart(this);
            return start>=0 && from>start;
        }
        @Override public int getSize(Paint p,CharSequence text,int from,int to,Paint.FontMetricsInt fm) {
            if(continuation(text,from)) return 0;
            if(fm!=null) {
                fm.top=fm.ascent=Math.round(-.95f*size);
                fm.bottom=fm.descent=Math.round(.22f*size);
            }
            return Math.round(Math.max(size,ink.measureText(label)+size*.36f)+size*.25f);
        }
        @Override public void draw(Canvas c,CharSequence s,int a,int b,float x,int top,int y,int bottom,Paint p) {
            float w=getSize(p,s,a,b,null);
            if(w==0) return;
            float cx=x+w/2f,cy=y-.36f*size;
            if(vertical) {c.save();c.rotate(-90,cx,cy);}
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
            if(vertical) c.restore();
        }
    }

    private record Endnote(Runnable action) {}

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
        for(Endnote ref:s.getSpans(from,to,Endnote.class)) {
            VerticalText.Hit hit=VerticalText.hit(l,s,x,y);
            if(hit!=null && hit.start()>=s.getSpanStart(ref) && hit.end()<=s.getSpanEnd(ref)) {
                view.post(ref.action());
                return true;
            }
        }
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
