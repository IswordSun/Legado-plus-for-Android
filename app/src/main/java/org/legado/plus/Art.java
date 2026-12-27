package org.legado.plus;

import android.content.Context;
import android.graphics.*;
import android.view.View;
import java.util.Random;

/** Small original illustrations, rendered at the actual screen density. */
final class Art extends View {
    private static final int DARK=0xff143e36, CREAM=0xfffff2cf;
    private final int design;
    private final String title;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path shape=new Path();
    private static final Bitmap GRAIN=grain();

    Art(Context c,int design,String title) {
        super(c);
        this.design=design;
        this.title=title;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    static Art coast(Context c) { return new Art(c,-2,null); }

    @Override protected void onMeasure(int width,int height) {
        if(design!=-2 && MeasureSpec.getMode(height)!=MeasureSpec.EXACTLY) {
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
    private void sea(Canvas c) {
        grad(c,0xffd3e7df,0xffffefc9,100,360);
        circle(c,0xffffae68,257,52,26);
        ridge(c,0xffb3cec1,360,93,13,4);
        ridge(c,0xff82afa2,360,99,10,13);
        ridge(c,0xff568c80,360,105,6,1);
        gradWater(c);
        Random r=new Random(18);
        for(int i=0;i<160;i++) {
            float x=130+r.nextInt(220), y=110+r.nextInt(50);
            rect(c,Math.abs(x-251)<18 ? 0x9affefb6:0x60f5f6d3,x,y,1+r.nextInt(16),.5f);
        }
        poly(c,0xff356f65,175,131,211,121,233,118,248,104,266,102,284,91,302,92,313,86,348,88,360,66,360,160,128,160,148,149,167,140);
        poly(c,0xff214f49,201,145,224,125,242,121,255,114,280,112,311,99,329,85,360,78,360,160,201,160);
        for(int i=0;i<80;i++) {
            float x=301+r.nextInt(60), y=103-(x-301)*.35f+r.nextInt(14), h=10+r.nextInt(24);
            pine(c,x,y,h,0xff204e42);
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
        bird(c,203,34,6,DARK); bird(c,217,28,4,DARK); bird(c,217,43,3.6f,DARK);
        for(int i=0;i<185;i++) {
            float x=156+r.nextInt(205), y=171-(x-156)*.25f+r.nextInt(20);
            pine(c,x,y,r.nextInt(23)+3,0xff103c37);
        }
        p.setColor(Color.WHITE);
        p.setShader(new LinearGradient(55,0,244,0,0xffe6efe3,0x00e6efe3,Shader.TileMode.CLAMP));
        c.drawRect(0,0,255,160,p);
        p.setShader(null);
    }
    private void gradWater(Canvas c) {
        c.save(); c.translate(0,109);
        grad(c,0xffc9dcd1,0xff6baea3,51,360);
        c.restore();
    }
    private void pine(Canvas c,float x,float y,float h,int color) {
        float w=h*.18f;
        poly(c,color,x,y-h,x+w*.7f,y-h*.5f,x+w*.4f,y-h*.5f,x+w,y-h*.23f,
                x+w*.55f,y-h*.25f,x+w*1.25f,y,x-w*1.25f,y,x-w*.5f,y-h*.25f,
                x-w,y-h*.23f,x-w*.4f,y-h*.5f,x-w*.7f,y-h*.5f);
    }

    private void cover(Canvas c) {
        Random r=new Random(11);
        int ink=DARK;
        switch(design) {
            case 0:
                c.save(); c.translate(-169,8); c.scale(.86f,.9f); sea(c); c.restore();
                grad(c,0xffdbeadf,0x00dbeadf,49,100);
                break;
            case 1:
                grad(c,0xffeee7c2,0xff96c0ae,150,100);
                circle(c,0xffffefb7,68,62,16);
                for(int i=0;i<4;i++) ridge(c,new int[]{0xff98b6a0,0xff659b88,0xff347767,0xff22584e}[i],100,88+i*12,11,16+i*2);
                for(int i=0;i<72;i++) pine(c,r.nextInt(102),147+r.nextInt(6),8+r.nextInt(30),0xff0b3c36);
                bird(c,35,56,4,DARK); bird(c,44,52,2,DARK);
                break;
            case 2:
                grad(c,0xffffb84d,0xfff97629,145,100);
                ink=0xff793719;
                for(int i=0;i<23;i++) circle(c,0x87fffcd0,r.nextInt(100),r.nextInt(98)+50,r.nextFloat()*2);
                c.save(); c.translate(50,98); c.rotate(-20);
                circle(c,0xffffebaf,0,0,34);
                circle(c,0xfff48316,0,0,30);
                for (int i=0;i<9;i++) {
                    c.rotate(40); rect(c,0xffffebb8,-1,0,2,31);
                    poly(c,0xffffbc31,1,4,1,27,7,27);
                }
                circle(c,0xffffebaf,0,0,4);
                p.setColor(0xff26604a); c.rotate(-24); c.drawOval(-2,-43,31,-32,p);
                c.restore();
                break;
            case 3:
                ink=CREAM;
                grad(c,0xff17233f,0xff346780,146,100);
                for(int i=0;i<92;i++) circle(c,0xb5ffffdc,r.nextInt(100),r.nextInt(120),r.nextFloat()*.75f);
                circle(c,0xffffe9af,57,80,25);
                for(int i=0;i<24;i++) circle(c,0x1fbc9668,42+r.nextInt(28),66+r.nextInt(29),r.nextFloat()*4);
                ridge(c,0xff263a54,100,110,6,1);
                ridge(c,0xff101c32,100,119,8,7);
                rect(c,0xff0d172b,47,99,16,19);
                poly(c,0xff0d172b,45,99,55,90,65,99);
                rect(c,0xffffad47,51,101,4,7); rect(c,CREAM,57,101,3,4);
                break;
            case 4:
                ink=0xfff8f8e8;
                grad(c,0xff417897,0xffa4cfcc,146,100);
                p.setColor(0x80ebfffb); p.setStrokeWidth(.45f);
                for(int i=0;i<132;i++) {
                    float x=r.nextInt(110),y=r.nextInt(147);
                    c.drawLine(x,y,x-3,y+r.nextInt(15),p);
                }
                p.setColor(0x90eef4e3);
                for(int i=0;i<4;i++) c.drawOval(20+i*13,110+i*7,53+i*13,111+i*7,p);
                c.save(); c.translate(51,92); c.rotate(12);
                rect(c,DARK,-.8f,-34,1.6f,52);
                p.setColor(0xffd94026); c.drawArc(-32,-32,32,24,180,180,true,p);
                p.setColor(0xffff7453); c.drawArc(-17,-32,17,24,180,180,true,p);
                c.restore();
                break;
            case 5:
                grad(c,0xffffedb5,0xffffd174,145,100);
                ridge(c,0xffcc9635,100,93,7,10);
                rect(c,0xff835526,66,64,2,32);
                for(int i=0;i<24;i++) circle(c,0xff315949,56+r.nextInt(25),62+r.nextInt(11),5+r.nextInt(5));
                ridge(c,0xffe7ad3c,100,104,7,2);
                for(int i=0;i<60;i++) {
                    c.save(); c.translate(r.nextInt(100),129+r.nextInt(37)); c.rotate(15+r.nextInt(17));
                    int color=i%2==0 ? 0xffb87d26:0xffffe599;
                    rect(c,color,0,-24,.7f,26);
                    for(int k=0;k<4;k++) {
                        poly(c,color,0,-22+k*3,4,-28+k*3,3,-23+k*3);
                        poly(c,color,0,-21+k*3,-4,-27+k*3,-3,-22+k*3);
                    }
                    c.restore();
                }
                break;
            case 6:
                grad(c,0xfff2c9bb,0xffedaa9b,145,100);
                ink=0xff783931;
                c.save(); c.rotate(-12,50,99);
                rect(c,0xfffdf3db,17,81,66,41);
                poly(c,0xffe2ba99,17,81,50,109,83,81);
                poly(c,0xfffffae3,17,81,50,107,83,81);
                circle(c,0xffb74431,50,106,4);
                c.restore();
                for(int i=0;i<8;i++) {
                    c.save(); c.translate(12+r.nextInt(81),i<5?53+r.nextInt(24):122+r.nextInt(18)); c.rotate(i*15);
                    for(int k=0;k<5;k++) {c.rotate(72); circle(c,0xfffff3e3,0,4,3);}
                    circle(c,0xffc96e45,0,0,1.9f); c.restore();
                }
                break;
            default:
                int[] colors={0xff1e625e,0xff435877,0xff93543e,0xff484445,0xff335440};
                c.drawColor(colors[Math.floorMod(title.hashCode(),colors.length)]);
                ink=CREAM;
                for (int i=0;i<12;i++) {
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(.45f); circle(c,0x80fff2ca,80,145,20+i*5);
                }
                p.setStyle(Paint.Style.FILL);
        }
        p.setColor(ink);
        p.setTypeface(Typeface.create("serif", Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(16.5f);
        p.setLetterSpacing(.065f);
        if(design<0 && title.length()<=16) {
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
        p.setTextSize(4.6f);
        p.setLetterSpacing(.18f);
        if (design>=0) c.drawText("短 篇  ·  0"+(design+1),51,43,p);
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
        if(design==-2) {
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
