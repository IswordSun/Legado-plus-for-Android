package org.legado.plus;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.Random;

/** Small original illustrations, rendered at the actual screen density. */
final class Art extends View {
    private static final int DARK=0xff143e36, CREAM=0xfffff2cf;
    private final String title;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape=new Path();
    private static final Bitmap GRAIN=grain();

    Art(Context c,String title) {
        super(c);
        this.title=title;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private AppAppearance scene;
    static Art coast(Page page) { return coast(page,page.appearance); }
    static Art coast(Context c,AppAppearance theme) {
        Art art=new Art(c,null);
        art.scene=theme;
        return art;
    }

    @Override protected void onMeasure(int width,int height) {
        if(title!=null && MeasureSpec.getMode(height)!=MeasureSpec.EXACTLY) {
            int size=MeasureSpec.getSize(width);
            setMeasuredDimension(size,Math.round(size*1.36f));
        } else super.onMeasure(width,height);
    }

    private static Bitmap grain() {
        int[] dots=new int[144*144];
        Random r=new Random(25);
        for(int i=0;i<dots.length;i++) dots[i]=(r.nextInt(21)<<24)|(r.nextBoolean()?0xffffff:0);
        return Bitmap.createBitmap(dots,144,144,Bitmap.Config.ARGB_8888);
    }

    private void poly(Canvas c,int color,float... xy) {
        shape.reset();
        shape.moveTo(xy[0],xy[1]);
        for(int i=2;i<xy.length;i+=2) shape.lineTo(xy[i],xy[i+1]);
        shape.close();
        p.setColor(color);
        c.drawPath(shape,p);
    }
    private void rect(Canvas c,int color,float x,float y,float w,float h) {
        p.setColor(color);
        c.drawRect(x,y,x+w,y+h,p);
    }
    private void circle(Canvas c,int color,float x,float y,float radius) {
        p.setColor(color);
        c.drawCircle(x,y,radius,p);
    }
    private void grad(Canvas c,int a,int b,int height,int width) {
        p.setColor(Color.WHITE);
        p.setShader(new LinearGradient(0,0,0,height,a,b,Shader.TileMode.CLAMP));
        c.drawRect(0,0,width,height,p);
        p.setShader(null);
    }
    private void ridge(Canvas c,int color,int span,int base,int amplitude,int seed) {
        Random r=new Random(seed);
        shape.reset();
        shape.moveTo(0,170);
        double bump=0;
        for(int i=0;i<=span;i++) {
            bump=bump*.89+(r.nextDouble()-.5)*.17;
            double h=Math.sin(i*.065+seed)+.35*Math.cos(i*.151+seed)+bump;
            shape.lineTo(i,base+amplitude*(float)h);
        }
        shape.lineTo(span,170);
        shape.close();
        p.setColor(color);
        c.drawPath(shape,p);
    }
    private void bird(Canvas c,float x,float y,float span,int color) {
        shape.reset();
        shape.moveTo(x-span,y);
        shape.quadTo(x-span*.2f,y-.5f,x,y+span*.4f);
        shape.quadTo(x+span*.3f,y-1,x+span,y-1);
        shape.quadTo(x+span*.3f,y,x,y+span*.72f);
        shape.close();
        p.setColor(color);
        c.drawPath(shape,p);
    }
    private int tint(int original,float weight) {
        if(scene.original()) return original;
        int tint=AppAppearance.mix(scene.paper(),scene.accent(),weight);
        return scene.dark()?tint:AppAppearance.mix(original,tint,.89f);
    }
    private void sea(Canvas c) {
        boolean night=scene.dark();
        grad(c,tint(0xffd3e7df,.14f),night?tint(0,.48f):0xffffefcf,100,360);
        if(night) {
            Random stars=new Random(31);
            for(int i=0;i<32;i++) circle(c,0xc0f5f1da,170+stars.nextInt(190),6+stars.nextInt(56),.45f+stars.nextFloat()*.55f);
        }
        circle(c,night?0xfffff0c7:0xffffae68,257,52,night?20:26);
        ridge(c,tint(0xffb3cec1,night?.32f:.26f),360,93,13,4);
        ridge(c,tint(0xff82afa2,night?.21f:.48f),360,99,10,13);
        ridge(c,tint(0xff568c80,night?.16f:.72f),360,105,6,1);
        gradWater(c);
        Random r=new Random(18);
        for(int i=0;i<160;i++) {
            float x=130+r.nextInt(220), y=110+r.nextInt(50);
            rect(c,Math.abs(x-251)<18 ? 0x9affefb6:0x60f5f6d3,x,y,1+r.nextInt(16),.5f);
        }
        poly(c,tint(0xff356f65,night?.12f:.80f),175,131,211,121,233,118,248,104,266,102,284,91,302,92,313,86,348,88,360,66,360,160,128,160,148,149,167,140);
        poly(c,tint(0xff214f49,night?.045f:.92f),201,145,224,125,242,121,255,114,280,112,311,99,329,85,360,78,360,160,201,160);
        for(int i=0;i<80;i++) {
            float x=301+r.nextInt(60), y=103-(x-301)*.35f+r.nextInt(14), h=10+r.nextInt(24);
            pine(c,x,y,h,tint(0xff204e42,night?.03f:.98f));
        }
        // Lantern room, parapet, plaster and the shaded side of the tower.
        c.save();
        c.translate(280,94);
        poly(c,0xfffffae6,-8,1,-4,-36,4,-36,9,1);
        poly(c,0xff98b6ac,1,-36,4,-36,9,1,3,1);
        poly(c,0xffca5a3e,-5,-27,5,-27,6,-19,-6,-19);
        rect(c,DARK,-6,-39,12,4);
        rect(c,0xfff48d55,-4,-47,8,8);
        rect(c,CREAM,-3,-46,4,6);
        rect(c,DARK,-5,-47,1.5f,9);
        rect(c,DARK,3.5f,-47,1.5f,9);
        poly(c,0xffb6462b,-7,-47,0,-53,7,-47);
        rect(c,DARK,-.55f,-56,1,4);
        rect(c,DARK,-2,-9,3,9);
        rect(c,DARK,-2,-16,2,3);
        rect(c,CREAM,-24,-9,17,10);
        poly(c,0xffba5737,-27,-9,-22,-15,-11,-15,-6,-9);
        rect(c,DARK,-21,-6,3,6);
        c.restore();
        if(!night) {
            bird(c,203,34,6,DARK); bird(c,217,28,4,DARK); bird(c,217,43,3.6f,DARK);
        }
        int foreground=scene.original()?0xff103c37:AppAppearance.mix(night?scene.paper():scene.accent(),Color.BLACK,.38f);
        for(int i=0;i<185;i++) {
            float x=156+r.nextInt(205), y=171-(x-156)*.25f+r.nextInt(20);
            pine(c,x,y,r.nextInt(23)+3,foreground);
        }
        p.setColor(Color.WHITE);
        int veil=scene.original()?0xffe6efe3:scene.soft();
        p.setShader(new LinearGradient(100,0,245,0,veil,veil&0xffffff,Shader.TileMode.CLAMP));
        c.drawRect(0,0,255,160,p);
        p.setShader(null);
    }
    private void gradWater(Canvas c) {
        c.save(); c.translate(0,109);
        grad(c,tint(0xffc9dcd1,scene.dark()?.34f:.2f),tint(0xff6baea3,scene.dark()?.06f:.53f),51,360);
        c.restore();
    }
    private void pine(Canvas c,float x,float y,float h,int color) {
        float w=h*.18f;
        poly(c,color,x,y-h,x+w*.7f,y-h*.5f,x+w*.4f,y-h*.5f,x+w,y-h*.23f,
                x+w*.55f,y-h*.25f,x+w*1.25f,y,x-w*1.25f,y,x-w*.5f,y-h*.25f,
                x-w,y-h*.23f,x-w*.4f,y-h*.5f,x-w*.7f,y-h*.5f);
    }

    private void cover(Canvas c) {
        int[] colors={0xff1e625e,0xff435877,0xff93543e,0xff484445,0xff335440};
        c.drawColor(colors[Math.floorMod(title.hashCode(),colors.length)]);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(.45f);
        for(int i=0;i<12;i++) circle(c,0x80fff2ca,80,145,20+i*5);
        p.setStyle(Paint.Style.FILL);
        p.setColor(CREAM);
        p.setTypeface(Typeface.create("serif", Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(16.5f);
        p.setLetterSpacing(.065f);
        if(title.length()<=16) {
            float width=p.measureText(title);
            if(width>84 && width<119) p.setTextSize(16.5f*83/width);
        }
        String left=title;
        for(int i=0;i<4 && !left.isEmpty();i++) {
            int n=p.breakText(left,true,84,null);
            if(n==0) break;
            String s=left.substring(0,n);
            if(i==3 && left.length()>n) s=left.substring(0,left.offsetByCodePoints(n,-1))+"…";
            c.drawText(s,51,32+i*21,p);
            left=left.substring(n);
        }
        p.setLetterSpacing(0);
        p.setColor(Color.WHITE);
        p.setShader(new LinearGradient(0,0,9,0,new int[]{0x40000000,0x08ffffff,0x30ffffff,0x26000000,0x00000000},
                new float[]{0,.2f,.42f,.63f,1},Shader.TileMode.CLAMP));
        c.drawRect(0,0,10,145,p);
        p.setShader(null);
    }

    @Override protected void onDraw(Canvas c) {
        int w=getWidth(), h=getHeight();
        if(w==0 || h==0) return;
        c.save();
        if(title==null) {
            c.scale(w/360f,h/160f);
            sea(c);
        } else {
            c.scale(w/100f,h/145f);
            cover(c);
        }
        c.restore();
        p.setColor(Color.WHITE);
        p.setShader(new BitmapShader(GRAIN,Shader.TileMode.REPEAT,Shader.TileMode.REPEAT));
        c.drawRect(0,0,w,h,p);
        p.setShader(null);
    }
}
