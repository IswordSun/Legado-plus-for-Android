// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;

/** Keep Android layout, selection and paragraph offsets in logical line coordinates. */
final class VerticalText {
    static final float ADVANCE=1.09f;
    private static final String OPENING="「『（《〈〔【“‘";
    private static final String CLOSING="，。！？；：、」』）》〉〕】”’)]";
    // Use vertical presentation forms only for paint. Preserve the work's
    // punctuation and UTF-16 indices for search, annotations and conversion.
    private static final String NORMAL="，、。！？：；「」『』《》〈〉（）【】〔〕…—()[]";
    private static final String FORMS ="︐︑︒︕︖︓︔﹁﹂﹃﹄︽︾︿﹀︵︶︻︼︹︺︙︱︵︶﹇﹈";

    // Each unstyled BMP Han character becomes exactly one Cell of the same
    // dimensions. Only compare continuous runs: indents, newlines, symbols,
    // annotations and embedded fonts must be measured with their own spans.
    static boolean uniform(Spanned text) {
        for(Object span:text.getSpans(0,text.length(),Object.class))
            if(!(span instanceof RichPage.Spacing)) return false;
        for(int i=0;i<text.length();i++) {
            char c=text.charAt(i);
            if(c<0x4e00 || c>0x9fff) return false;
        }
        return text.length()>0;
    }

    private static int nextSupplement(CharSequence text,int start) {
        for(int i=start;i<text.length();i++) {
            if(!Character.isHighSurrogate(text.charAt(i))) continue;
            int cp=Character.codePointAt(text,i);
            if(cp>=0x20000 && cp<=0x323af) return i;
        }
        return -1;
    }

    // Selectable TextViews cache the individual DynamicLayout blocks. Rebind
    // only affected runs so a newly installed glyph appears on the open page.
    static void refreshSupplement(android.text.Spannable text) {
        for(int i=nextSupplement(text,0);i>=0;i=nextSupplement(text,i+2)) {
            for(Run run:text.getSpans(i,i+2,Run.class)) {
                int a=text.getSpanStart(run),b=text.getSpanEnd(run),flags=text.getSpanFlags(run);
                text.removeSpan(run);
                text.setSpan(run,a,b,flags);
            }
        }
    }

    static void apply(SpannableStringBuilder text,int room,float em,android.content.Context context) {
        int columnCells=room/Math.max(1,Math.round(em*ADVANCE));
        // Resolve the optional font on the loader thread, never on draw.
        if(nextSupplement(text,0)>=0) LocalFonts.prepareSupplement(context);
        // Snapshot only the pre-existing replacements (notes and images).
        java.util.BitSet reserved=new java.util.BitSet();
        for(ReplacementSpan span:text.getSpans(0,text.length(),ReplacementSpan.class))
            reserved.set(text.getSpanStart(span),text.getSpanEnd(span));
        for(Title title:text.getSpans(0,text.length(),Title.class))
            keepTitleClauses(text,title,reserved);
        keepShortGlosses(text,reserved,room,em);
        keepReadings(text,reserved,room,em);
        for(RichPage.Format style:text.getSpans(0,text.length(),RichPage.Format.class))
            if(style.raised()) attachLabel(text,style,reserved,columnCells);
        attachSeals(text,reserved,columnCells,room,em);
        for(int i=0,j;i<text.length();i=j) {
            int cp=Character.codePointAt(text,i);
            j=i+Character.charCount(cp);
            if(reserved.get(i) || Character.isWhitespace(cp)) continue;
            if(cp<0x2000) {
                if(cp!='[' && cp!='(') continue;
                int end=editorialEnd(text,i,reserved,columnCells);
                if(end==i) continue;
                j=end;
            } else {
                int end=punctuationEnd(text,i,j,reserved,columnCells);
                if(end>j && text.nextSpanTransition(i,end,android.text.style.CharacterStyle.class)<end) {
                    if(text.getSpans(i,end,android.text.style.ClickableSpan.class).length==0) {
                        attachStyled(text,i,end,null,reserved);
                        j=end;
                        continue;
                    }
                } else j=end;
            }
            text.setSpan(new Cell(),i,j,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    record Title(float em,int room) {}

    // A short title phrase following a full-width space can wrap as one
    // unit. Keep every original character and its selectable position.
    private static void keepTitleClauses(SpannableStringBuilder text,Title title,java.util.BitSet reserved) {
        int a=text.getSpanStart(title),b=text.getSpanEnd(title);
        text.removeSpan(title);
        for(int space=a+1;space<b;space++) {
            if(text.charAt(space)!='　') continue;
            int start=space+1,end=start,count=0,seals=0;
            while(end<b) {
                if(reserved.get(end)) {
                    ReplacementSpan[] spans=text.getSpans(end,end+1,ReplacementSpan.class);
                    if(spans.length!=1 || !(spans[0] instanceof ReaderImages.Picture picture) ||
                            !picture.columnGlyph || ++seals>4 || text.getSpanStart(picture)!=end ||
                            text.getSpanEnd(picture)>b || text.getSpanEnd(picture)-start>256) {
                        count=0;
                        break;
                    }
                    end=text.getSpanEnd(picture);
                    continue;
                }
                int cp=Character.codePointAt(text,end);
                if(cp=='　' || cp=='\n' || cp=='\r') break;
                if(++count>24 || !(Character.isIdeographic(cp) || "（）〔〕".indexOf(cp)>=0 ||
                        (seals>0 && CLOSING.indexOf(cp)>=0))) {
                    count=0;
                    break;
                }
                end+=Character.charCount(cp);
            }
            if(count<2 || (seals==0 && count>16) ||
                    text.getSpans(start,end,android.text.style.ClickableSpan.class).length!=0) continue;
            keepRun(text,start,end,reserved,title.room(),title.em());
        }
    }

    // Measure visible advances, including a single cell for an image glyph
    // regardless of the length of its alternative text.
    private static void keepRun(SpannableStringBuilder text,int start,int end,java.util.BitSet reserved,
                                int room,float em) {
        TextPaint paint=new TextPaint();
        for(int i=start,j;i<end && room>=0;i=j) {
            if(reserved.get(i)) {
                ReaderImages.Picture picture=text.getSpans(i,i+1,ReaderImages.Picture.class)[0];
                j=text.getSpanEnd(picture);
                room-=picture.getSize(paint,text,i,j,null);
                continue;
            }
            j=text.nextSpanTransition(i,end,MetricAffectingSpan.class);
            paint.setTextSize(em);
            for(MetricAffectingSpan span:text.getSpans(i,j,MetricAffectingSpan.class))
                span.updateMeasureState(paint);
            room-=Math.round(paint.getTextSize()*ADVANCE)*Character.codePointCount(text,i,j);
        }
        if(room<0) return;
        if(text.nextSpanTransition(start,end,MetricAffectingSpan.class)<end || reserved.get(start))
            attachStyled(text,start,end,null,reserved);
        else {
            text.setSpan(new Cell(),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            reserved.set(start,end);
        }
    }

    // Keep adjacent em-sized edition seals with the first cell of the gloss.
    // A normal figure, badge, linked image or interrupted sequence stays independent.
    private static void attachSeals(SpannableStringBuilder text,java.util.BitSet reserved,int cells,
                                    int room,float em) {
        ReaderImages.Picture[] art=text.getSpans(0,text.length(),ReaderImages.Picture.class);
        if(art.length==0) return;
        java.util.Arrays.sort(art,java.util.Comparator.comparingInt(text::getSpanStart));
        for(int i=0;i<art.length;) {
            int first=i++,start=text.getSpanStart(art[first]),letters=text.getSpanEnd(art[first]);
            if(!art[first].columnGlyph) continue;
            while(i<art.length && art[i].columnGlyph && text.getSpanStart(art[i])==letters)
                letters=text.getSpanEnd(art[i++]);
            if(i-first>4 || letters>=text.length() || reserved.get(letters)) continue;
            int cp=Character.codePointAt(text,letters);
            if(!Character.isIdeographic(cp) && OPENING.indexOf(cp)<0 && CLOSING.indexOf(cp)<0) continue;
            int limit=punctuationEnd(text,letters,letters+Character.charCount(cp),reserved,cells);
            // A picture can be the base of a superscript. The ordinary
            // quote rule would bind only the first digit of e.g. 〔十四〕.
            if(OPENING.indexOf(cp)>=0) {
                for(RichPage.Format style:text.getSpans(letters,letters+1,RichPage.Format.class)) {
                    if(!style.raised() || text.getSpanStart(style)!=letters) continue;
                    int end=text.getSpanEnd(style);
                    int taken=reserved.nextSetBit(letters);
                    if((taken<0 || taken>=end) && shortLabel(text,letters,end))
                        limit=Math.max(limit,end);
                }
                if(limit==letters+1) continue;
            }
            // A rare character may be encoded as an image inside quotes.
            // Keep its opening quote on the same column, including at a page cut.
            int leading=0;
            if(start>0 && !reserved.get(start-1) && OPENING.indexOf(text.charAt(start-1))>=0) {
                leading=1;
                start--;
            }
            if(text.nextSpanTransition(letters,limit,android.text.style.CharacterStyle.class)<limit ||
                    text.getSpans(start,limit,android.text.style.ClickableSpan.class).length!=0) continue;
            if(leading+2*(i-first)+Character.codePointCount(text,letters,limit)>cells) {
                // The conservative cell estimate can separate two small seals
                // on a short screen. Try their actual advances before wrapping.
                keepRun(text,start,limit,reserved,room,em);
                continue;
            }

            // Pictures carry their own sizes. Let the first letter's type
            // and colour cover the run so Android cannot split it at a span edge.
            for(MetricAffectingSpan span:text.getSpans(start,limit,MetricAffectingSpan.class)) {
                if(span instanceof ReplacementSpan) continue;
                int a=text.getSpanStart(span),b=text.getSpanEnd(span),flags=text.getSpanFlags(span);
                if(b<=letters) {
                    text.removeSpan(span);
                    if(a<start) text.setSpan(span,a,start,flags);
                } else if(a>start) text.setSpan(span,start,b,flags);
            }
            Seals run=new Seals(java.util.Arrays.copyOfRange(art,first,i),leading,letters-start);
            for(ReaderImages.Picture picture:run.pictures) bindPicture(text,picture,run);
            text.setSpan(run,start,limit,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            reserved.set(start,limit);
        }
    }

    // Each original bitmap range stays discoverable by the viewport loader.
    private static void bindPicture(SpannableStringBuilder text,ReaderImages.Picture picture,Run run) {
        int a=text.getSpanStart(picture),b=text.getSpanEnd(picture);
        text.removeSpan(picture);
        picture.attached=run;
        text.setSpan((ReaderImages.Illustrated)()->picture,a,b,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    // Match one short reading, never an arbitrary bracketed expression.
    // Bitmap characters are allowed only before the picture spans are bound.
    private static int readingEnd(SpannableStringBuilder text,int start,java.util.BitSet reserved,
                                  boolean pictures) {
        char open=text.charAt(start);
        boolean quoted=open=='「' || open=='『';
        boolean term=quoted || open=='《' || open=='〈';
        int maxChars=quoted?4:term?8:6;
        char close=term?(char)(open+1):open=='['?']':')';
        int end=start+1;
        for(int count=0;count<maxChars && end<text.length();count++) {
            if(reserved.get(end)) {
                if(!pictures) break;
                ReplacementSpan[] spans=text.getSpans(end,end+1,ReplacementSpan.class);
                if(spans.length!=1 || !(spans[0] instanceof ReaderImages.Picture image) ||
                        !image.columnGlyph || text.getSpanStart(image)!=end) break;
                end=text.getSpanEnd(image);
            } else {
                int cp=Character.codePointAt(text,end);
                if(!((cp>=0x3400 && cp<=0x9fff) || (cp>=0x20000 && cp<=0x323af) ||
                        cp==0x25cb || cp==0x3007 || (!term && count>0 && cp==0x3002))) break;
                end+=Character.charCount(cp);
            }
            if(end<text.length() && !reserved.get(end) && text.charAt(end)==close) return end+1;
        }
        return start;
    }

    // Include the seals introducing a title. A separate replacement run
    // would otherwise detach them from the gloss at a column boundary.
    private static int precedingSeals(SpannableStringBuilder text,int start,java.util.BitSet reserved) {
        for(int n=0;n<4 && start>0 && reserved.get(start-1);n++) {
            ReplacementSpan[] spans=text.getSpans(start-1,start,ReplacementSpan.class);
            if(spans.length!=1 || !(spans[0] instanceof ReaderImages.Picture image) ||
                    !image.columnGlyph || text.getSpanEnd(image)!=start) break;
            start=text.getSpanStart(image);
        }
        return start;
    }

    // attachStyled wraps the remaining portion of a style after binding a
    // picture or quoted term. Read its original format but use the new range.
    private static int smallTextEnd(SpannableStringBuilder text,int at) {
        for(MetricAffectingSpan span:text.getSpans(at,at+1,MetricAffectingSpan.class))
            if(span.getUnderlying() instanceof RichPage.Format style && style.smallText())
                return text.getSpanEnd(span);
        return at;
    }

    // Bind two seals to a small-type sentence before processing any work
    // title inside it. A final full-width separator belongs outside the run.
    private static void keepShortGlosses(SpannableStringBuilder text,java.util.BitSet reserved,
                                         int room,float em) {
        for(ReaderImages.Picture seal:text.getSpans(0,text.length(),ReaderImages.Picture.class)) {
            int letters=text.getSpanEnd(seal);
            if(!seal.columnGlyph || letters<=0 || letters>=text.length() || reserved.get(letters)) continue;
            int start=precedingSeals(text,letters,reserved);
            if(start==text.getSpanStart(seal) || letters-start>256 ||
                    text.getSpans(start,letters,ReaderImages.Picture.class).length!=2) continue;
            int end=smallTextEnd(text,letters),next=reserved.nextSetBit(letters);
            if(end<=letters) continue;
            if(next>=0 && next<end) end=next;
            if(text.charAt(end-1)=='　' || text.charAt(end-1)==' ') end--;
            if(end-letters<2 || end-letters>16 || "。！？".indexOf(text.charAt(end-1))<0 ||
                    Character.codePointCount(text,letters,end)>8) continue;
            int i=letters;
            while(i<end && !Character.isWhitespace(text.charAt(i))) i++;
            if(i!=end) continue;
            if(start>0 && !reserved.get(start-1) && OPENING.indexOf(text.charAt(start-1))>=0) start--;
            if(text.getSpans(start,end,android.text.style.ClickableSpan.class).length==0)
                keepRun(text,start,end,reserved,room,em);
        }
    }

    // Short work titles and pairs of readings may include styled text,
    // pictures and a raised reference. Keep the original offsets. A run
    // too large for a fresh column falls through to ordinary wrapping.
    private static void keepReadings(SpannableStringBuilder text,java.util.BitSet reserved,
                                     int room,float em) {
        for(int i=0;i<text.length();i++) {
            char open=text.charAt(i);
            if(open=='◇' && !reserved.get(i)) {
                keepComment(text,i,reserved,room,em);
                continue;
            }
            if((open!='(' && open!='《' && open!='〈' && open!='「' && open!='『') || reserved.get(i)) continue;
            int end=readingEnd(text,i,reserved,true);
            if(end==i) continue;
            if(open=='(') {
                // A source line break inside a gloss may collapse to a space.
                int seam=end;
                if(seam<text.length() && text.charAt(seam)==' ' && !reserved.get(seam)) seam++;
                if(seam>=text.length() || text.charAt(seam)!='[' || reserved.get(seam)) continue;
                end=readingEnd(text,seam,reserved,true);
                if(end==seam) continue;
            }
            // Reserve the opening quote before binding the title. Once the
            // title becomes a replacement, punctuationEnd cannot reach it.
            int start=i;
            while(start>0 && i-start<2 && !reserved.get(start-1) &&
                    OPENING.indexOf(text.charAt(start-1))>=0) start--;
            start=precedingSeals(text,start,reserved);
            if(end-start>256) continue;
            int limit=end;
            if(end<text.length()) {
                for(RichPage.Format style:text.getSpans(end,end+1,RichPage.Format.class))
                    if(style.raised() && text.getSpanStart(style)==end && shortLabel(text,end,text.getSpanEnd(style)))
                        limit=text.getSpanEnd(style);
                limit=closingEnd(text,limit);
            }
            int next=reserved.nextSetBit(end);
            if((next<0 || next>=limit) && text.getSpans(start,limit,android.text.style.ClickableSpan.class).length==0)
                keepRun(text,start,limit,reserved,room,em);
            i=end-1;
        }
    }

    // In small-type glosses ◇ belongs to what follows. In particular,
    // do not treat the preface's literal 「◇」 as a new comment.
    private static void keepComment(SpannableStringBuilder text,int start,java.util.BitSet reserved,
                                    int room,float em) {
        int limit=smallTextEnd(text,start),first=start+1;
        int next=reserved.nextSetBit(first);
        if(next>=0) limit=Math.min(limit,next);
        if(first>=limit) return;
        boolean quoted="「『《〈".indexOf(text.charAt(first))>=0;
        int base=quoted?first+1:first;
        if(base>=limit || !Character.isIdeographic(Character.codePointAt(text,base))) return;
        int word=quoted?readingEnd(text,first,reserved,false):first;
        int min=closingEnd(text,word>first?word:Character.offsetByCodePoints(text,base,1));
        if(min>limit || text.getSpans(start,min,android.text.style.ClickableSpan.class).length!=0) return;
        // Try a complete short sentence first. If it cannot fit, keep
        // the separator with the first character or the quoted term.
        int pos=base;
        for(int n=base-first;n<=7 && pos<limit;n++) {
            int cp=Character.codePointAt(text,pos);
            pos+=Character.charCount(cp);
            if("。！？".indexOf(cp)>=0) {
                int end=closingEnd(text,pos);
                if(!quoted && end>min && end<=limit &&
                        text.getSpans(start,end,android.text.style.ClickableSpan.class).length==0)
                    keepRun(text,start,end,reserved,room,em);
                break;
            }
            if(quoted && cp=='」') quoted=false;
            else if(!Character.isIdeographic(cp)) break;
        }
        if(!reserved.get(start)) keepRun(text,start,min,reserved,room,em);
    }

    private static int editorialEnd(SpannableStringBuilder text,int start,
                                    java.util.BitSet reserved,int columnCells) {
        int end=readingEnd(text,start,reserved,false);
        if(end==start || Character.codePointCount(text,start,end)>columnCells ||
                text.nextSpanTransition(start,end,android.text.style.CharacterStyle.class)<end) return start;
        int limit=closingEnd(text,end),taken=reserved.nextSetBit(end);
        if((taken<0 || taken>=limit) &&
                text.nextSpanTransition(start,limit,android.text.style.CharacterStyle.class)==limit) {
            if(Character.codePointCount(text,start,limit)<=columnCells) return limit;
            // In a four-cell column split [甲乙]。 after 甲 so the next
            // punctuation run can keep 乙]。 together.
            int last=Character.offsetByCodePoints(text,end-1,-1);
            if(last>start+1 && Character.codePointCount(text,last,limit)<=columnCells) return last;
        }
        return end;
    }

    // Nested quotes often end with three marks (e.g. 『字』。」).
    private static int closingEnd(CharSequence text,int end) {
        int start=end;
        while(end<text.length() && end-start<4 && CLOSING.indexOf(text.charAt(end))>=0) end++;
        return end;
    }

    // Keep short punctuation runs with the preceding glyph. Callers handle
    // changes of type and colour without merging links or replacement spans.
    private static int punctuationEnd(SpannableStringBuilder text,int start,int next,
                                      java.util.BitSet reserved,int columnCells) {
        int end=next;
        char first=text.charAt(start);
        if(OPENING.indexOf(first)>=0) {
            if(end<text.length() && OPENING.indexOf(text.charAt(end))>=0) end++;
            if(end==text.length()) return next;
            int base=Character.codePointAt(text,end);
            if(base<0x2000 || Character.isWhitespace(base) || OPENING.indexOf(base)>=0) return next;
            end+=Character.charCount(base);
        } else if((first=='…' || first=='—') && end<text.length() && text.charAt(end)==first) {
            end++;
        }
        end=closingEnd(text,end);
        if(end==next || Character.codePointCount(text,start,end)>columnCells) return next;
        int taken=reserved.nextSetBit(start);
        if(taken>=0 && taken<end) return next;
        return end;
    }

    private static boolean shortLabel(CharSequence text,int start,int end) {
        if(start<0 || end<=start || end-start>16 || Character.codePointCount(text,start,end)>8) return false;
        for(int i=start;i<end;i++) if(Character.isWhitespace(text.charAt(i))) return false;
        return true;
    }

    // Android treats separate replacement spans as separate line-break
    // opportunities, even inside a short superscript such as 〔三〕.
    private static void attachLabel(SpannableStringBuilder text,RichPage.Format style,
                                    java.util.BitSet reserved,int columnCells) {
        int start=text.getSpanStart(style),end=text.getSpanEnd(style);
        if(!shortLabel(text,start,end)) return;
        int left=start,right=end;
        while(left>0 && start-left<2 && CLOSING.indexOf(text.charAt(left-1))>=0) left--;
        if(left>0) {
            int cp=Character.codePointBefore(text,left);
            if(cp>=0x2000 && !Character.isWhitespace(cp)) left-=Character.charCount(cp);
        }
        right=closingEnd(text,end);
        // Keep ordinary cell wrapping at extreme zoom or in a short viewport.
        if(Character.codePointCount(text,left,right)>columnCells) return;
        int next=reserved.nextSetBit(left);
        if(next>=0 && next<right) return;
        attachStyled(text,left,right,style,reserved);
    }

    private static void attachStyled(SpannableStringBuilder text,int left,int right,RichPage.Format style,
                                     java.util.BitSet reserved) {
        // Keep the source string and offsets intact. A span boundary inside
        // the group would split the run again, so apply its local type and
        // colour to each cell here and keep paragraph-wide spans in place.
        Label label=new Label(right-left);
        for(MetricAffectingSpan span:text.getSpans(left,right,MetricAffectingSpan.class)) {
            int a=text.getSpanStart(span),b=text.getSpanEnd(span);
            if(a<=left && b>=right && span!=style) continue;
            if(span instanceof ReaderImages.Picture picture) {
                java.util.Arrays.fill(label.formats,a-left,b-left,picture);
                bindPicture(text,picture,label);
                continue;
            }
            for(int i=Math.max(left,a);i<Math.min(right,b);i++)
                if(!(label.formats[i-left] instanceof ReaderImages.Picture)) label.formats[i-left]=span;
            text.removeSpan(span);
            if(a<left) text.setSpan(span,a,left,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if(b>right) text.setSpan(MetricAffectingSpan.wrap(span),right,b,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        text.setSpan(label,left,right,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        reserved.set(left,right);
    }

    // Keep a nonbreaking run atomic for line layout, but expose its internal
    // glyph boundaries to selection, annotations and search. Always measure
    // prefixes starting at the original run so Label's per-cell styles match.
    private abstract static class Run extends ReplacementSpan {
        static void measurePaint(Layout layout,Spanned text,int start,int stop,TextPaint paint) {
            paint.set(layout.getPaint());
            for(MetricAffectingSpan span:text.getSpans(start,stop,MetricAffectingSpan.class))
                if(!(span instanceof ReplacementSpan)) span.updateMeasureState(paint);
        }
        int prefix(Layout layout,Spanned text,int start,int stop) {
            TextPaint paint=new TextPaint();
            measurePaint(layout,text,start,stop,paint);
            return getSize(paint,text,start,stop,null);
        }
    }

    record Band(int top,int bottom) {}

    // The selection may cover only the superscript inside an unbreakable
    // title. Use the same axis as Cell.draw, keeping a straight rule across
    // mixed sizes. Pictures and seals still need the whole column.
    static Band inkBand(Layout layout,Spanned text,int a,int b,int top,int baseline,int bottom) {
        float low=bottom,high=top;
        TextPaint base=new TextPaint(),ink=new TextPaint();
        for(ReplacementSpan run:text.getSpans(a,b,ReplacementSpan.class)) {
            if(!(run instanceof Cell || run instanceof Label)) return new Band(top,bottom);
            int start=text.getSpanStart(run),end=text.getSpanEnd(run);
            Run.measurePaint(layout,text,start,end,base);
            int stop=Math.min(b,end);
            for(int i=Math.max(a,start);i<stop;) {
                ink.set(base);
                if(run instanceof Label label) {
                    MetricAffectingSpan span=label.formats[i-start];
                    if(span instanceof ReaderImages.Picture) return new Band(top,bottom);
                    ink.baselineShift=0;
                    if(span!=null) span.updateMeasureState(ink);
                    do { i++; } while(i<stop && label.formats[i-start]==span);
                } else i=stop;
                float center=baseline+ink.baselineShift+(ink.ascent()+ink.descent())/2;
                float radius=ink.getTextSize()*ADVANCE/2;
                low=Math.min(low,center-radius);
                high=Math.max(high,center+radius);
            }
        }
        if(low>=high) return new Band(top,bottom);
        return new Band(Math.max(top,(int)Math.floor(low)),Math.min(bottom,(int)Math.ceil(high)));
    }

    static float boundary(Layout layout,Spanned text,int line,int at) {
        if(at==layout.getLineEnd(line)) return layout.getLineRight(line);
        for(Run run:text.getSpans(at,at,Run.class)) {
            int start=text.getSpanStart(run);
            if(start<at && at<text.getSpanEnd(run))
                return layout.getPrimaryHorizontal(start)+run.prefix(layout,text,start,at);
        }
        return layout.getPrimaryHorizontal(at);
    }

    record Hit(int start,int end,boolean picture) {
        Hit(int start,int end) { this(start,end,false); }
    }

    static Hit hit(Layout layout,Spanned text,float x,float y) {
        if(layout==null || y<0 || y>=layout.getHeight()) return null;
        int line=layout.getLineForVertical((int)y);
        int a=layout.getLineStart(line),b=layout.getLineVisibleEnd(line);
        if(b<=a || x<layout.getLineLeft(line) || x>=layout.getLineRight(line)) return null;
        // Layout treats a replacement as one stop. Inspect both neighbours
        // of the native stop, including the smaller type inside a label.
        int stop=layout.getOffsetForHorizontal(line,x);
        for(Run run:text.getSpans(stop,stop,Run.class)) {
            int start=text.getSpanStart(run),end=text.getSpanEnd(run);
            if(start<a || end>b) continue;
            float relative=x-layout.getPrimaryHorizontal(start);
            if(relative<0 || relative>=run.prefix(layout,text,start,end)) continue;
            int first=start;
            if(run instanceof Seals seals) {
                first+=seals.skip;
                if(seals.leading>0 && relative<run.prefix(layout,text,start,start+seals.leading))
                    return new Hit(start,start+seals.leading);
                if(relative<run.prefix(layout,text,start,first)) return new Hit(start+seals.leading,first,true);
            }
            for(int i=first,j;i<end;i=j) {
                j=i+Character.charCount(Character.codePointAt(text,i));
                if(run instanceof Label label && label.formats[i-start] instanceof ReaderImages.Picture picture) {
                    while(j<end && label.formats[j-start]==picture) j++;
                    if(relative<run.prefix(layout,text,start,j)) return new Hit(i,j,true);
                    continue;
                }
                if(relative<run.prefix(layout,text,start,j)) return new Hit(i,j);
            }
        }
        // A terminal seal has no following letter to bind to. Keep its alt
        // text out of TextView's native word selection, just like bound seals.
        for(ReaderImages.Picture picture:text.getSpans(stop,stop,ReaderImages.Picture.class)) {
            if(!picture.columnGlyph) continue;
            int start=text.getSpanStart(picture),end=text.getSpanEnd(picture);
            if(start<a || end>b) continue;
            float relative=x-layout.getPrimaryHorizontal(start);
            if(relative>=0 && relative<picture.getSize(layout.getPaint(),text,start,end,null))
                return new Hit(start,end,true);
        }
        return null;
    }

    static int nearest(Layout layout,Spanned text,int line,float x) {
        int first=layout.getLineStart(line),last=layout.getLineVisibleEnd(line);
        if(first==last || x<=layout.getLineLeft(line)) return first;
        if(x>=layout.getLineRight(line)) return last;
        Hit cell=hit(layout,text,x,layout.getLineTop(line));
        if(cell==null) return Math.min(last,layout.getOffsetForHorizontal(line,x));
        float midpoint=(boundary(layout,text,line,cell.start)+boundary(layout,text,line,cell.end))/2;
        return x<midpoint?cell.start:cell.end;
    }

    private static final class Seals extends Run {
        final ReaderImages.Picture[] pictures;
        final int leading,skip;
        private final Cell cell=new Cell();
        Seals(ReaderImages.Picture[] pictures,int leading,int skip) {
            this.pictures=pictures;
            this.leading=leading;
            this.skip=skip;
        }

        @Override public int getSize(Paint p,CharSequence s,int a,int b,Paint.FontMetricsInt fm) {
            if(fm!=null) p.getFontMetricsInt(fm);
            int size=leading==0?0:cell.getSize(p,s,a,a+leading,null);
            if(b<=a+leading) return size;
            for(ReaderImages.Picture picture:pictures) {
                Paint.FontMetricsInt image=fm==null?null:new Paint.FontMetricsInt();
                size+=picture.getSize(p,s,a,b,image);
                if(fm!=null) {
                    fm.top=Math.min(fm.top,image.top);
                    fm.ascent=Math.min(fm.ascent,image.ascent);
                }
            }
            return size+(a+skip<b?cell.getSize(p,s,a+skip,b,null):0);
        }
        @Override public void draw(Canvas c,CharSequence s,int a,int b,float x,int top,int y,int bottom,Paint p) {
            if(leading>0) {
                cell.draw(c,s,a,a+leading,x,top,y,bottom,p);
                x+=cell.getSize(p,s,a,a+leading,null);
            }
            for(ReaderImages.Picture picture:pictures) {
                picture.draw(c,s,a,b,x,top,y,bottom,p);
                x+=picture.getSize(p,s,a,b,null);
            }
            if(a+skip<b) cell.draw(c,s,a+skip,b,x,top,y,bottom,p);
        }
    }

    private static final class Label extends Run {
        final MetricAffectingSpan[] formats;
        private final Cell cell=new Cell();
        Label(int length) { formats=new MetricAffectingSpan[length]; }

        private int place(Canvas canvas,Paint base,CharSequence text,int a,int b,float x,int y,Paint.FontMetricsInt fm) {
            int width=0;
            TextPaint ink=new TextPaint();
            for(int i=a,j;i<b;i=j) {
                j=i+Character.charCount(Character.codePointAt(text,i));
                ink.set(base);
                ink.baselineShift=0;
                MetricAffectingSpan span=formats[i-a];
                if(span instanceof ReaderImages.Picture picture) {
                    // Count a seal once even if its alt text covers several characters.
                    while(j<b && formats[j-a]==picture) j++;
                    if(canvas!=null) {
                        // A gloss may be smaller than its enclosing chapter title.
                        // Align adjacent seals to the first letter of that gloss.
                        int next=j;
                        while(next<b && formats[next-a] instanceof ReaderImages.Picture) next++;
                        if(next<b && formats[next-a]!=null) formats[next-a].updateMeasureState(ink);
                        picture.draw(canvas,text,i,j,x+width,0,y+ink.baselineShift,0,ink);
                    }
                    Paint.FontMetricsInt image=fm==null?null:new Paint.FontMetricsInt();
                    width+=picture.getSize(ink,text,i,j,image);
                    if(fm!=null) {
                        fm.top=Math.min(fm.top,image.top);
                        fm.ascent=Math.min(fm.ascent,image.ascent);
                    }
                    continue;
                }
                if(span!=null) span.updateDrawState(ink);
                if(text.charAt(i)=='—' && j<b && text.charAt(j)=='—' && formats[j-a]==span) j++;
                if(canvas!=null) cell.draw(canvas,text,i,j,x+width,0,y+ink.baselineShift,0,ink);
                width+=cell.getSize(ink,text,i,j,null);
            }
            return width;
        }
        @Override public int getSize(Paint p,CharSequence s,int a,int b,Paint.FontMetricsInt fm) {
            if(fm!=null) p.getFontMetricsInt(fm);
            return place(null,p,s,a,b,0,0,fm);
        }
        @Override public void draw(Canvas c,CharSequence s,int a,int b,float x,int top,int y,int bottom,Paint p) {
            place(c,p,s,a,b,x,y,null);
        }
    }

    private static final class Cell extends Run {
        private int advance(Paint p) {
            return Math.max(1,Math.round(p.getTextSize()*ADVANCE));
        }
        @Override public int getSize(Paint p,CharSequence s,int a,int b,Paint.FontMetricsInt fm) {
            if(fm!=null) p.getFontMetricsInt(fm);
            return advance(p)*Character.codePointCount(s,a,b);
        }
        @Override public void draw(Canvas c,CharSequence s,int a,int b,float x,int top,int y,int bottom,Paint p) {
            int step=advance(p);
            float cy=y+(p.ascent()+p.descent())/2;
            for(int i=a,j;i<b;i=j,x+=step) {
                j=i+Character.charCount(Character.codePointAt(s,i));
                // The canvas is already turned for the column. Paint a single
                // stroke but leave the two logical cells independently selectable.
                if(s.charAt(i)=='—' && j<b && s.charAt(j)=='—') {
                    boolean bold=p.isFakeBoldText() || (p.getTypeface()!=null && p.getTypeface().isBold());
                    int stroke=Math.max(1,Math.round(p.getTextSize()*(bold?0.10f:0.06f)));
                    int inset=Math.max(1,step/16);
                    int edge=Math.round(cy-stroke/2f);
                    c.drawRect(x+inset,edge,x+2*step-inset,edge+stroke,p);
                    x+=step;
                    j++;
                    continue;
                }
                drawOne(c,s,i,j,x+step/2f,cy,y,p);
            }
        }
        private void drawOne(Canvas c,CharSequence s,int a,int b,float cx,float cy,int y,Paint p) {
            if(b-a==2) p=LocalFonts.glyphPaint(p,Character.codePointAt(s,a));
            int save=c.save();
            c.rotate(-90,cx,cy);
            int mark=NORMAL.indexOf(s.charAt(a));
            String form=mark<0?null:FORMS.substring(mark,mark+1);
            if(form!=null && p.hasGlyph(form)) {
                c.drawText(form,cx-p.measureText(form)/2,y,p);
            } else {
                if(mark>=0 && mark<3) c.translate(p.getTextSize()*.49f,-p.getTextSize()*.49f);
                else if(mark>=7) c.rotate(90,cx,cy);
                c.drawText(s,a,b,cx-p.measureText(s,a,b)/2,y,p);
            }
            c.restoreToCount(save);
        }
    }
}
