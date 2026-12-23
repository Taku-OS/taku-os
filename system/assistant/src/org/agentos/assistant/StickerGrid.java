package org.agentos.assistant;

import java.util.*;
import static org.agentos.assistant.StickerMatch.*;

/**
 * WhatsApp's Recents tab is ordered, not a frequency table. When Android's 24 KiB
 * inspector truncates the tree, verify the selected clock and the Create Sticker
 * tile on the leased screen. Other tabs, scrolled lists and unknown layouts fail
 * closed. No chat bubble or caption is ever used as a candidate.
 */
final class StickerGrid {
    private final Pixels page;
    private final double dp;
    private final int width, height;

    StickerGrid(Pixels page,double dp) {
        this.page=page;
        this.dp=dp;
        width=page.w;
        height=page.h;
        require(dp>=1 && dp<=5 && width>=260*dp && height>=380*dp,"UNKNOWN_PANEL_SCALE");
    }
    private int px(double units){return (int)Math.round(units*dp);}
    private int color(int x,int y) {return page.pixels[y*width+x];}
    private int light(int x,int y) {
        int c=color(x,y);
        return ((c>>>16&255)*3+(c>>>8&255)*6+(c&255))/10;
    }
    private boolean green(int x,int y) {
        int c=color(x,y),r=c>>>16&255,g=c>>>8&255,b=c&255;
        return g>=90 && g>r+48 && g>b+10;
    }

    private boolean clock(int cx,int cy) {
        // Selected clock is a filled 20 dp disc with hands pointing up and down-right.
        int face=light(cx-px(5),cy+px(2)), background=light(cx-px(13),cy);
        if(Math.abs(face-background)<95) return false;
        int same=0, outside=0;
        for(int i=0;i<16;i++) {
            double angle=i*Math.PI/8;
            int x=(int)Math.round(Math.cos(angle)*dp*7.3),y=(int)Math.round(Math.sin(angle)*dp*7.3);
            if(Math.abs(light(cx+x,cy+y)-face)<53) same++;
            int u=(int)Math.round(Math.cos(angle)*dp*11.9),v=(int)Math.round(Math.sin(angle)*dp*11.9);
            if(Math.abs(light(cx+u,cy+v)-background)<48) outside++;
        }
        if(same<14 || outside<14) return false;
        for(int[] p:new int[][]{{0,-3},{0,-1},{2,2},{3,3}}) {
            int x=cx+px(p[0]), y=cy+px(p[1]);
            if(Math.abs(light(x,y)-face)<65) return false;
        }
        return true;
    }

    private boolean maker(int cx,int cy) {
        // WhatsApp's green sticker outline contains a negative-space plus.
        int greenPixels=0;
        for(int dx:new int[]{-6,-4,4,6}) for(int dy:new int[]{-5,-3,3,5}) {
            if(green(cx+px(dx),cy+px(dy))) greenPixels++;
        }
        if(greenPixels<12 || green(cx,cy)) return false;
        int center=light(cx,cy);
        if(Math.abs(center-light(cx-px(24),cy))>35 ||
                Math.abs(center-light(cx+px(24),cy))>35) return false;
        int outer=0;
        for(int d:new int[]{-12,12}) {
            if(!green(cx+px(d),cy)) outer++;
            if(!green(cx,cy+px(d))) outer++;
        }
        return outer==4;
    }

    static boolean blank(Pixels p,Box b) {
        require(b.inside(p),"INVALID_CELL");
        int min=255,max=0;
        for(int y=b.t+2;y<b.b-2;y+=2) for(int x=b.l+2;x<b.r-2;x+=2) {
            int c=p.pixels[y*p.w+x], v=((c>>>16&255)+(c>>>8&255)+(c&255))/3;
            min=Math.min(min,v); max=Math.max(max,v);
        }
        return max-min<22;
    }

    List<Box> cells() {
        int clockY=-1;
        boolean rtl=false;
        for(int y=height-px(17);y>=height*.65 && clockY<0;y--) {
            for(int dx=-2;dx<=2;dx++) {
                int x=px(20)+dx;
                if(clock(x,y) || clock(width-1-x,y)) {
                    clockY=y;
                    rtl=!clock(x,y);
                    break;
                }
            }
        }
        require(clockY>=0,"OPEN_RECENT_STICKERS");
        int columns=0,originY=0;
        for(int n=3;n<=12;n++) {
            double step=(double)width/n;
            if(step<dp*64 || step>dp*106) continue;
            int cx=(int)Math.round(rtl ? width-step/2 : step/2);
            int first=-1, last=-1;
            for(int y=clockY-px(68);y>=Math.max(px(30),height*.08);y--) {
                if(maker(cx,y)) {
                    if(last<0) last=y;
                    first=y;
                } else if(first>0 && y<first-px(3)) break;
            }
            if(first<0) continue;
            require(columns==0,"UNCERTAIN_GRID");
            columns=n;
            originY=(first+last)/2+px(9.5);
        }
        require(columns>0,"RECENTS_TOP_REQUIRED");
        int side=px(72);
        List<Box> boxes=new ArrayList<>();
        boolean gap=false;
        for(int n=1;n<=32;n++) {
            int column=rtl ? columns-1-n%columns : n%columns;
            int cx=(int)Math.round((column+.5)*width/columns), cy=originY+px(80)*(n/columns);
            if(cy+side/2>clockY-px(19)) {
                require(gap || boxes.size()>=8,"EXPAND_RECENTS_PANEL");
                break;
            }
            int half=Math.min(side/2,width/(2*columns)-1);
            Box cell=new Box(cx-half,cy-half,cx+half,cy+half);
            if(blank(page,cell)) gap=true;
            else {
                require(!gap || boxes.size()>=8,"INCOMPLETE_GRID");
                if(gap) break;
                boxes.add(cell);
            }
        }
        require(!boxes.isEmpty(),"NO_RECENT_STICKERS");
        return boxes;
    }
}
