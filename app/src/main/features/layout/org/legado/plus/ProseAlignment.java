// SPDX-License-Identifier: AGPL-3.0-only
package org.legado.plus;

import android.os.Build;
import android.text.*;
import android.text.style.AlignmentSpan;
import android.text.style.MetricAffectingSpan;
import android.text.style.ReplacementSpan;
import android.widget.TextView;

/** Horizontal prose only. Never insert spaces into the string: all selection,
 * lookup and sync anchors refer to the original UTF-16 offsets. */
final class ProseAlignment {
    private ProseAlignment() {}

    static int mode(boolean prose) {
        return prose && Build.VERSION.SDK_INT>=35 ? Layout.JUSTIFICATION_MODE_INTER_CHARACTER :
                Layout.JUSTIFICATION_MODE_NONE;
    }

    static void apply(TextView view,boolean prose) {
        view.setJustificationMode(mode(prose));
        if(Build.VERSION.SDK_INT<35 && prose) {
            view.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
            view.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        }
    }

    // Android 8–14 can stretch words separated by spaces but not continuous
    // Han text. Use a measured span per wrapped line on the layout worker.
    // A metric span also moves carets, highlights, links and hit testing.
    private static final class Tracking extends MetricAffectingSpan {
        private final float extra;
        Tracking(float px) { extra=px; }
        private void adjust(TextPaint p) {
            p.setLetterSpacing(p.getLetterSpacing()+extra/Math.max(1,p.getTextSize()));
        }
        @Override public void updateMeasureState(TextPaint p) { adjust(p); }
        @Override public void updateDrawState(TextPaint p) { adjust(p); }
    }

    private static StaticLayout measure(CharSequence text,TextPaint paint,int width) {
        return measure(text,paint,width,Layout.BREAK_STRATEGY_SIMPLE,Layout.HYPHENATION_FREQUENCY_NONE);
    }

    private static StaticLayout measure(CharSequence text,TextPaint paint,int width,int breaks,int hyphens) {
        return StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                .setIncludePad(false).setBreakStrategy(breaks).setHyphenationFrequency(hyphens).build();
    }

    // Android justifies the text runs around each ReplacementSpan, leaving
    // the span itself unspaced. Reserve an equal part of the remaining width
    // for each private glyph. Never move a wrap or fill a paragraph's last line.
    static void spaceWebGlyphs(Spanned text,TextPaint paint,int width,int breaks,int hyphens) {
        if(width<=0 || text.length()<4 || Build.VERSION.SDK_INT<35) return;
        StaticLayout lines=measure(text,paint,width,breaks,hyphens);
        boolean adjusted=false;
        for(int i=0;i+1<lines.getLineCount();i++) {
            int start=lines.getLineStart(i),end=lines.getLineEnd(i);
            if(end<=start || text.charAt(end-1)=='\n' || lines.getParagraphDirection(i)!=Layout.DIR_LEFT_TO_RIGHT)
                continue;
            end=lines.getLineVisibleEnd(i);
            if(end-start<3 || text.getSpans(start,end,AlignmentSpan.class).length!=0) continue;
            var letters=text.getSpans(start,end,CompanionGlyphs.Ink.class);
            if(letters.length==0 || hasInlineObject(text,start,end)) continue;
            float slack=width-lines.getLineRight(i);
            int gaps=Character.codePointCount(text,start,end)-1;
            if(gaps<2 || slack<1 || slack>paint.getTextSize()*3) continue;
            float step=(slack-.5f)/gaps;
            if(step>paint.getTextSize()*.22f) continue;
            int reserved=0;
            adjusted=true;
            for(int j=0;j<letters.length;j++) {
                var letter=letters[j];
                int pos=text.getSpanStart(letter);
                int next=Math.min((int)slack,Math.round(step*(j+1)));
                int extra=next-reserved;
                letter.track(extra,pos==start?0:pos+1==end?extra:extra*.5f);
                reserved=next;
            }
        }
        // Breaks are resolved independently for each paragraph. Rounding
        // and line balancing may change them. Preserve the unmodified layout
        // for just that paragraph instead of disabling spacing for a chapter.
        if(!adjusted) return;
        StaticLayout check=measure(text,paint,width,breaks,hyphens);
        int first=0;
        boolean moved=false;
        for(int i=0;i<lines.getLineCount();i++) {
            int start=lines.getLineStart(i),end=lines.getLineEnd(i);
            if(end<=start) continue;
            int current=check.getLineForOffset(start);
            moved|=check.getLineStart(current)!=start || check.getLineEnd(current)!=end;
            if(end<text.length() && text.charAt(end-1)!='\n') continue;
            if(moved) {
                for(var letter:text.getSpans(first,end,CompanionGlyphs.Ink.class)) letter.track(0,0);
                moved=false;
            }
            first=end;
        }
    }

    private static boolean sameWraps(Layout before,Layout after) {
        if(before.getLineCount()!=after.getLineCount()) return false;
        for(int i=1;i<before.getLineCount();i++)
            if(before.getLineStart(i)!=after.getLineStart(i)) return false;
        return true;
    }

    private static boolean hasInlineObject(Spanned text,int start,int end) {
        for(ReplacementSpan span:text.getSpans(start,end,ReplacementSpan.class))
            if(!(span instanceof CompanionGlyphs.Ink)) return true;
        return false;
    }

    static CharSequence legacy(CharSequence text,TextPaint paint,int width) {
        if(width<=0 || text.length()<4) return text;
        StaticLayout layout=measure(text,paint,width);
        SpannableStringBuilder result=null;
        String raw=text.toString();
        for(int i=0;i+1<layout.getLineCount();i++) {
            int start=layout.getLineStart(i), end=layout.getLineEnd(i);
            if(end<=start || raw.charAt(end-1)=='\n' || layout.getParagraphDirection(i)!=Layout.DIR_LEFT_TO_RIGHT)
                continue;
            while(end>start && Character.isWhitespace(raw.charAt(end-1))) end--;
            float slack=width-layout.getLineRight(i);
            if(slack<=1 || slack>paint.getTextSize()*3 || end-start<4) continue;
            if(text instanceof Spanned s && (s.getSpans(start,end,AlignmentSpan.class).length>0 ||
                    hasInlineObject(s,start,end))) continue;
            boolean cjk=false;
            for(int k=start;k<end;) {
                int cp=raw.codePointAt(k);
                if(Character.isIdeographic(cp) || (cp>=0x3040 && cp<=0x30ff)) { cjk=true; break; }
                k+=Character.charCount(cp);
            }
            if(!cjk) continue;
            // Leave a subpixel rounding allowance so a fallback face cannot
            // push a trailing punctuation mark onto a new line.
            float gap=(slack-0.75f)/raw.codePointCount(start,end);
            if(gap>paint.getTextSize()*.22f) continue;
            if(result==null) result=new SpannableStringBuilder(text);
            result.setSpan(new Tracking(gap),start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if(result==null) return text;
        // A font can shape a run differently with tracking enabled. Preserve
        // the original wrap points if that would change any page boundary.
        return sameWraps(layout,measure(result,paint,width))?result:text;
    }
}
