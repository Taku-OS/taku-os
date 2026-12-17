package org.agentos.assistant;

import java.util.*;

/** Compare only foreground colors against a known sticker cell. No labels or file order influence selection. */
final class StickerMatch {
    static final int SAMPLE=1500,COARSE=184,REFINE=520;
    static final class Pixels {
        final int w,h;
        final int[] pixels;
        Pixels(int w,int h,int[] pixels){this.w=w;this.h=h;this.pixels=pixels;}
    }
    static final class Box {
        final int l,t,r,b,w,h;
        Box(int left, int top, int right, int bottom) {
            l=left; t=top; r=right; b=bottom;
            w=r-l; h=b-t;
            require(l>=0 && t>=0 && w>=36 && h>=36 && Math.min(w,h)>.8*Math.max(w,h),"CLIPPED_STICKER");
        }
        boolean inside(Pixels page) {return r<=page.w && b<=page.h;}
        double cx(){return (l+r)*.5;}
        double cy(){return (t+b)*.5;}
        int size(){return Math.min(w,h);}
    }
    static final class Sample {
        final int id;
        int count=0;
        final float[] x=new float[SAMPLE],y=new float[SAMPLE];
        final int[] color=new int[SAMPLE];
        final float[] clearX=new float[400],clearY=new float[400];
        int clear;

        final float xl,xr,yt,yb;
        Sample(Pixels p,int id) {
            this.id=id;
            int edge=Math.max(p.w,p.h),total=0;
            int left=p.w,right=0,top=p.h,bottom=0;
            // Reservoir sampling gives a deterministic, evenly distributed foreground mask.
            int random=0xc123ac51;
            for (int j=0;j<p.h;j++)for(int i=0;i<p.w;i++){
                int c=p.pixels[j*p.w+i],alpha=c>>>24;
                if(alpha<225)continue;
                left=Math.min(left,i);top=Math.min(top,j);right=Math.max(right,i+1);bottom=Math.max(bottom,j+1);
                total++;
                random^=random<<13;random^=random>>>17;random^=random<<5;
                int k=total<=SAMPLE ? total-1 : (random & 0x7fffffff)%total;
                if(k>=SAMPLE)continue;
                x[k]=(i+.5f-.5f*p.w)/edge;
                y[k]=(j+.5f-.5f*p.h)/edge;
                color[k]=c;
            }
            // Negative space distinguishes a small one-color shape from a larger lookalike.
            for(int j=0;j<20;j++) for(int i=0;i<20;i++) {
                int u=(i*2+1)*p.w/40, v=(j*2+1)*p.h/40;
                if((p.pixels[v*p.w+u]>>>24)<12) {
                    clearX[clear]=(u+.5f-.5f*p.w)/edge;
                    clearY[clear]=(v+.5f-.5f*p.h)/edge;
                    clear++;
                }
            }
            count=Math.min(SAMPLE,total);
            require(count>=256 && total>=p.w*p.h/50,"INSUFFICIENT_FOREGROUND");
            xl=(left-p.w*.5f)/edge;xr=(right-p.w*.5f)/edge;
            yt=(top-p.h*.5f)/edge;yb=(bottom-p.h*.5f)/edge;
        }
    }

    static final class Fit {
        final Sample s;
        double scale,x,y,score=Double.POSITIVE_INFINITY;
        int bad;
        Fit(Sample s){this.s=s;}

        void test(Pixels page,Box b,double side,double cx,double cy,int max){
            if(side<=0 || cx+side*s.xl<b.l-1 || cx+side*s.xr>b.r+1 ||
               cy+side*s.yt<b.t-1 || cy+side*s.yb>b.b+1) return;
            int n=Math.min(max,s.count),sum=0,miss=0;
            for (int k=0;k<n;k++){
                int u=(int)(cx+s.x[k]*side),v=(int)(cy+s.y[k]*side);
                if(u<b.l || u>=b.r || v<b.t || v>=b.b)return;
                int actual=page.pixels[v*page.w+u],wanted=s.color[k];
                int err=Math.abs((actual&255)-(wanted&255))+
                        Math.abs(((actual>>>8)&255)-((wanted>>>8)&255))+
                        Math.abs(((actual>>>16)&255)-((wanted>>>16)&255));
                if(err>165)miss++;
                sum+=Math.min(360,err);
            }
            // Prefer the observed cell scale over a tiny crop with similar flat colors.
            double loss=(sum/3.0+miss*26.0)/n + (8*Math.abs(side-b.size())
                    +5*(Math.abs(cx-b.cx())+Math.abs(cy-b.cy())))/b.size();
            if(loss<score){
                x=cx;y=cy;scale=side;score=loss;bad=miss;
            }
        }

        void refine(Pixels page,Box b,double jump,int max){
            double sx=x,sy=y,sz=scale;
            score=Double.POSITIVE_INFINITY;
            for(int dz=-1;dz<=1;dz++)for(int dy=-1;dy<=1;dy++)for(int dx=-1;dx<=1;dx++)
                test(page,b,sz+dz*jump*2,sx+dx*jump,sy+dy*jump,max);
        }

        void checkShape(Pixels page,Box box) {
            if(!Double.isFinite(score) || score>45 || s.clear<20) return;
            int[] points=new int[s.clear];
            int n=0;
            for(int i=0;i<s.clear;i++) {
                int u=(int)(x+scale*s.clearX[i]), v=(int)(y+scale*s.clearY[i]);
                if(u<box.l || u>=box.r || v<box.t || v>=box.b) continue;
                int c=page.pixels[v*page.w+u];
                points[n++]=((c>>16&255)+2*(c>>8&255)+(c&255))/4;
            }
            if(n<20) return;
            Arrays.sort(points,0,n);
            int background=points[n/2],different=0;
            for(int i=0;i<n;i++) if(Math.abs(points[i]-background)>40)different++;
            // Reject occluded or inconsistent transparent areas, but allow JPEG ringing.
            if(different>Math.max(n*.20,24)) score=Double.POSITIVE_INFINITY;
        }

        void align(Pixels page,Box b) {
            double edge=b.size();
            for(int iz=0;iz<=8;iz++)for(int iy=-3;iy<=3;iy++)for(int ix=-3;ix<=3;ix++)
                test(page,b,edge*(.76+.04*iz),b.cx()+edge*.02*ix,b.cy()+edge*.02*iy,COARSE);
            if(!Double.isFinite(score))return;
            refine(page,b,edge*.022,REFINE);
            refine(page,b,edge*.011,REFINE);
            refine(page,b,edge*.0055,SAMPLE);
            refine(page,b,edge*.00275,SAMPLE);
            refine(page,b,edge*.001375,SAMPLE);
            checkShape(page,b);
        }
    }

    static final class Evidence {
        final double[] scores;
        Evidence(int candidates) {
            scores=new double[candidates];
            Arrays.fill(scores,Double.POSITIVE_INFINITY);
        }
        // Compare different phases of a looping animation to its deterministic representative frame.
        void add(Pixels page, Box box, List<Sample> samples) {
            require(box.inside(page),"INVALID_CELL");
            if(StickerGrid.blank(page,box))return;
            for(Sample sample:samples) {
                Fit fit=new Fit(sample);
                fit.align(page,box);
                if(fit.bad<=sample.count*.18) scores[sample.id]=Math.min(scores[sample.id],fit.score);
            }
        }
        int winner(int slot) {
            double first=Double.POSITIVE_INFINITY, second=Double.POSITIVE_INFINITY;
            int index=-1;
            for(int i=0;i<scores.length;i++) {
                if(scores[i]<first) {second=first;first=scores[i];index=i;}
                else if(scores[i]<second) second=scores[i];
            }
            require(first<=27,"NO_CONFIDENT_MATCH_"+slot);
            require(second-first>=Math.max(5,first*.32),"AMBIGUOUS_MATCH_"+slot);
            return index;
        }
    }

    static void require(boolean condition,String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }
}
