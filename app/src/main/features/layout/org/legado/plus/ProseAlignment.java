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
        return StaticLayout.Builder.obtain(text,0,text.length(),paint,width)
                .setIncludePad(false).setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE).build();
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
                    s.getSpans(start,end,ReplacementSpan.class).length>0)) continue;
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
        StaticLayout measured=measure(result,paint,width);
        if(measured.getLineCount()!=layout.getLineCount()) return text;
        for(int i=1;i<layout.getLineCount();i++)
            if(measured.getLineStart(i)!=layout.getLineStart(i)) return text;
        return result;
    }
}
