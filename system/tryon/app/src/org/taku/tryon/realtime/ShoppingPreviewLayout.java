// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** View-only geometry for the video reference. Never changes a camera stream. */
final class ShoppingPreviewLayout {
    static final int TOOLBAR_DP = 48;
    static final int COMPARE_DP = 44;
    private ShoppingPreviewLayout() {}

    /** The floating frame survives fullscreen/compact; those modes must never overwrite it. */
    static final class FloatingFrame {
        private final boolean screenOutfit;
        int width, x, y;
        boolean moved;
        FloatingFrame() { this(false); }
        FloatingFrame(boolean screenOutfit) { this.screenOutfit = screenOutfit; }
        void move(int nextX, int nextY) { x = nextX; y = nextY; moved = true; }
        void resize(int nextWidth) { width = Math.max(1, nextWidth); }
        ShoppingIslandGeometry.Layout layout(ShoppingIslandGeometry.Display d, float density, ShoppingIslandGeometry.Mode mode) {
            return layout(d, density, mode, false);
        }
        ShoppingIslandGeometry.Layout layout(ShoppingIslandGeometry.Display d, float density, ShoppingIslandGeometry.Mode mode, boolean character) {
            ShoppingIslandGeometry.Layout result = screenOutfit && !character && mode != ShoppingIslandGeometry.Mode.COMPACT
                    ? screenOutfitLayout(d, density, mode, width, moved, x, y)
                    : applicationOverlayLayout(d, density, mode, width, moved, x, y, character);
            if (mode == ShoppingIslandGeometry.Mode.PREVIEW) {
                x = result.window().x(); y = result.window().y();
                if (width > 0) width = result.window().width();
            }
            return result;
        }
    }

    /** Current-screen outfits have a portrait viewport between two independent control rows. */
    private static ShoppingIslandGeometry.Layout screenOutfitLayout(ShoppingIslandGeometry.Display d, float density,
            ShoppingIslandGeometry.Mode mode, int requestedWidth, boolean moved, int previousX, int previousY) {
        int sw = Math.max(1, d.width()), sh = Math.max(1, d.height());
        int left = clamp(d.insetLeft(), 0, sw - 1), right = clamp(sw - Math.max(0, d.insetRight()), left + 1, sw);
        int bottom = clamp(sh - Math.max(0, d.insetBottom()), 1, sh);
        int safeTop = clamp(Math.max(d.insetTop(), ShoppingIslandGeometry.trustedHole(d, density) ? d.cutoutBottom() : 0),
                0, bottom - 1);
        int toolbar = dp(TOOLBAR_DP, density), footer = dp(COMPARE_DP, density);
        int defaultTop = Math.max(dp(72, density), safeTop + dp(8, density));
        if (mode == ShoppingIslandGeometry.Mode.FULLSCREEN) {
            boolean shortDisplay = bottom - safeTop < dp(480, density);
            int controlsTop = clamp(shortDisplay ? safeTop + dp(8, density) : defaultTop,
                    safeTop, bottom - toolbar - footer - 1);
            int videoTop = controlsTop + toolbar;
            int footerBottom = shortDisplay ? bottom - dp(8, density) : sh - dp(74, density);
            int footerTop = clamp(footerBottom - footer, videoTop + 1, bottom - footer);
            int width = right - left;
            int height = Math.max(1, Math.min(footerTop - videoTop, Math.round(width * 4f / 3f)));
            int y = clamp((sh - height) / 2, videoTop, footerTop - height);
            // The backplate continues under gesture navigation. Only the controls need safe insets.
            return new ShoppingIslandGeometry.Layout(new ShoppingIslandGeometry.Box(left, 0, width, sh),
                    new ShoppingIslandGeometry.Box(0, y, width, height), videoTop, controlsTop, footerTop,
                    bottom, -1, -1, 0, 0, 0);
        }
        int margin = Math.min(dp(8, density), (right - left - 1) / 2);
        int availableWidth = right - left - margin * 2;
        int availableHeight = bottom - safeTop;
        int maxVideo = Math.max(1, availableHeight - toolbar - footer);
        // Keep the three 48dp buttons usable on short landscape displays. FIT_CENTER
        // letterboxes the image when even the minimum card can't fit its full 3:4 ratio.
        int maxWidth = Math.min(availableWidth, Math.max(dp(164, density), Math.round(maxVideo * .75f)));
        int width = clamp(requestedWidth > 0 ? requestedWidth : dp(224, density),
                Math.min(dp(164, density), maxWidth), maxWidth);
        int videoHeight = Math.min(maxVideo, Math.round(width * 4f / 3f));
        int height = Math.min(availableHeight, toolbar + videoHeight + footer);
        int x = clamp(moved ? previousX : right - dp(16, density) - width, left + margin, right - margin - width);
        int y = clamp(moved ? previousY : defaultTop, safeTop, bottom - height);
        return new ShoppingIslandGeometry.Layout(new ShoppingIslandGeometry.Box(x, y, width, height),
                new ShoppingIslandGeometry.Box(0, toolbar, width, videoHeight), toolbar, 0,
                toolbar + videoHeight, height, -1, -1, 0, 0, 0);
    }

    static String countdown(long seconds) {
        long remaining = Math.max(0, seconds);
        return remaining / 60 + ":" + (remaining % 60 < 10 ? "0" : "") + remaining % 60;
    }

    enum OutfitLayer { VIDEO, FALLBACK, HIDDEN }

    /** Only display an app-owned pill while compact and without a system island.
     * Opening keyframes must never resurrect it after the notification is removed. */
    static OutfitLayer outfitLayer(boolean ready, boolean collapsed, boolean systemCompact,
                                   float bodyAlpha, float pillAlpha) {
        if (!ready) return OutfitLayer.HIDDEN;
        if (bodyAlpha > 0) return OutfitLayer.VIDEO;
        if (collapsed && !systemCompact && pillAlpha > 0) return OutfitLayer.FALLBACK;
        return OutfitLayer.HIDDEN;
    }

    /** Only the immediately visible character window reacts; outfit retains its result-driven reveal. */
    static final class DisplayState {
        private ShoppingIslandGeometry.Display applied;
        void applied(ShoppingIslandGeometry.Display display) { applied=display; }
        boolean needsReflow(ShoppingIslandGeometry.Display display, boolean attached, boolean closed,
                            boolean closing, boolean character) {
            return character&&attached&&!closed&&!closing&&!display.equals(applied);
        }
    }

    static ShoppingIslandGeometry.Layout applicationOverlayLayout(ShoppingIslandGeometry.Display d, float density,
            ShoppingIslandGeometry.Mode mode, int requestedWidth, boolean moved, int previousX, int previousY) {
        return applicationOverlayLayout(d, density, mode, requestedWidth, moved, previousX, previousY, false);
    }

    static ShoppingIslandGeometry.Layout applicationOverlayLayout(ShoppingIslandGeometry.Display d, float density,
            ShoppingIslandGeometry.Mode mode, int requestedWidth, boolean moved, int previousX, int previousY, boolean character) {
        if (mode == ShoppingIslandGeometry.Mode.COMPACT) return shoppingCompact(d, density, false);
        if (mode == ShoppingIslandGeometry.Mode.FULLSCREEN) return fullscreen(d, density);
        return floatingPreview(d, density, requestedWidth, moved, previousX, previousY, character);
    }

    /** A stable independent toolbar keeps controls outside both the camera and returned image. */
    private static ShoppingIslandGeometry.Layout floatingPreview(ShoppingIslandGeometry.Display d, float density,
            int requestedWidth, boolean moved, int previousX, int previousY, boolean character) {
        int sw=Math.max(1,d.width()), sh=Math.max(1,d.height());
        int left=clamp(d.insetLeft(),0,sw-1),right=clamp(sw-Math.max(0,d.insetRight()),left+1,sw);
        int bottom=clamp(sh-Math.max(0,d.insetBottom()),1,sh);
        int safeTop=Math.max(0,d.insetTop());
        if(ShoppingIslandGeometry.trustedHole(d,density))safeTop=Math.max(safeTop,d.cutoutBottom());
        int top=clamp(safeTop,0,bottom-1),margin=Math.min(dp(8,density),Math.max(0,(right-left-1)/2));
        int availableWidth=Math.max(1,right-left-margin*2);
        int availableHeight=Math.max(1,bottom-top-Math.min(dp(8,density),Math.max(0,bottom-top-1)));
        int header=Math.min(Math.max(0,availableHeight-1),dp(TOOLBAR_DP,density));
        // Character frames use FIT_CENTER. Match their portrait ratio to avoid side bars by the grip.
        float heightRatio=character?4f/3f:1.2f;
        int maxWidth=Math.min(availableWidth,Math.max(1,Math.round(Math.max(1,availableHeight-header)/heightRatio)));
        // Leave room for a drag region and both full-size touch targets.
        int width=clamp(requestedWidth>0?requestedWidth:Math.round((right-left)*.45f),Math.min(maxWidth,dp(164,density)),maxWidth);
        int videoHeight=Math.min(Math.max(1,availableHeight-header),Math.max(1,Math.round(width*heightRatio)));
        int height=Math.min(availableHeight,header+videoHeight);
        // The outfit card still opens horizontally centered on the lens. The drag handle and
        // actions always rest below the status bar, including on the first frame after a drag.
        int center=!character&&ShoppingIslandGeometry.trustedHole(d,density)
                ?(d.cutoutLeft()+d.cutoutRight())/2:(left+right)/2;
        int x=clamp(moved?previousX:center-width/2,left+margin,Math.max(left+margin,right-margin-width));
        int y=clamp(moved?previousY:top,top,Math.max(top,bottom-height));
        return new ShoppingIslandGeometry.Layout(new ShoppingIslandGeometry.Box(x,y,width,height),
                new ShoppingIslandGeometry.Box(0,header,width,Math.max(1,height-header)),header,
                0,height,height,-1,-1,dp(32,density),dp(104,density),0);
    }

    static boolean movable(boolean attached, boolean closed, boolean closing, boolean captureHidden,
                           ShoppingIslandGeometry.Mode mode, boolean moving) {
        return attached&&!closed&&!closing&&!captureHidden&&mode==ShoppingIslandGeometry.Mode.PREVIEW&&!moving;
    }

    /** Only the system host can receive taps above the status bar. Keep fallback actions reachable. */
    static ShoppingIslandGeometry.Layout shoppingCompact(ShoppingIslandGeometry.Display d, float density,
                                                         boolean statusBarHost) {
        int sw=Math.max(1,d.width()),bottom=Math.max(1,d.height()-Math.max(0,d.insetBottom()));
        boolean hole=statusBarHost && ShoppingIslandGeometry.trustedHole(d,density);
        int cx=hole?(d.cutoutLeft()+d.cutoutRight())/2:sw/2;
        int cy=hole?(d.cutoutTop()+d.cutoutBottom())/2:Math.max(0,d.insetTop())+dp(22,density);
        int rightLobe=dp(104,density);
        if(hole){
            int laneLeft=Math.max(Math.max(0,d.insetLeft()),dp(112,density));
            int laneRight=Math.min(sw-Math.max(0,d.insetRight()),sw-dp(128,density));
            int available=laneRight-(cx+dp(20,density));
            if(cx-dp(52,density)<laneLeft||available<dp(32,density)){
                hole=false;cx=sw/2;cy=Math.max(0,d.insetTop())+dp(22,density);
            }else rightLobe=Math.min(rightLobe,available);
        }
        // Without a lens the label follows the close target directly.
        int width=Math.min(sw,dp(hole ? 72 : 44,density)+rightLobe),height=Math.min(bottom,dp(44,density));
        int x=clamp(hole?cx-dp(52,density):(sw-width)/2,0,sw-width);
        int y=clamp(cy-height/2,0,bottom-height),visual=Math.min(height,dp(32,density));
        return new ShoppingIslandGeometry.Layout(new ShoppingIslandGeometry.Box(x,y,width,height),
                new ShoppingIslandGeometry.Box(0,0,1,1),visual,(height-visual)/2,height,height,
                hole?cx-x-dp(12,density):-1,hole?cx-x+dp(12,density):-1,
                dp(32,density),rightLobe,hole?dp(24,density):0);
    }

    private static ShoppingIslandGeometry.Layout fullscreen(ShoppingIslandGeometry.Display d, float density) {
        int sw = Math.max(1, d.width()), sh = Math.max(1, d.height());
        int left = clamp(d.insetLeft(), 0, sw - 1), right = clamp(sw - Math.max(0, d.insetRight()), left + 1, sw);
        int bottom = clamp(sh - Math.max(0, d.insetBottom()), 1, sh);
        int safeTop = Math.max(0, d.insetTop());
        if (ShoppingIslandGeometry.trustedHole(d, density)) safeTop = Math.max(safeTop, d.cutoutBottom());
        int top = clamp(safeTop, 0, bottom - 1);
        int width = right - left, height = bottom;
        int pad = Math.min(dp(12, density), Math.max(0, (width - 1) / 2));
        int controlsTop = Math.min(height - 1, top + dp(8, density));
        int header = Math.min(height - 1, controlsTop + dp(TOOLBAR_DP, density) + dp(12, density));
        int videoWidth = Math.max(1, width - pad * 2);
        int availableHeight = Math.max(1, bottom - header);
        // A portrait result is fitted inside this viewport, never stretched or re-captured.
        int videoHeight = Math.min(availableHeight, Math.max(1, Math.round(videoWidth * 1.9f)));
        return new ShoppingIslandGeometry.Layout(new ShoppingIslandGeometry.Box(left, 0, width, height),
                new ShoppingIslandGeometry.Box(pad, header, videoWidth, videoHeight), header, controlsTop,
                videoHeight + header, videoHeight + header, -1, -1, dp(32, density), dp(106, density), 0);
    }

    /** Keep the controls inside their dedicated row throughout the fullscreen animation. */
    static ShoppingIslandGeometry.Box shoppingControls(ShoppingIslandGeometry.Layout layout, float density) {
        var window=layout.window();
        int top=clamp(layout.headerContentTop(),0,Math.max(0,window.height()-1));
        int room=Math.max(1,layout.video().y()-top);
        int target=Math.max(1,Math.min(dp(TOOLBAR_DP,density),Math.min(window.width()/2,Math.min(window.height(),room))));
        int edge=Math.min(Math.max(dp(4,density),layout.video().x()),Math.max(0,window.width()-target*2));
        int x=Math.max(0,window.width()-target*2-edge);
        return new ShoppingIslandGeometry.Box(x,Math.min(top,Math.max(0,window.height()-target)),
                Math.min(window.width(),target*2),target);
    }

    /** Same portrait content in both modes; the mini viewport only clips its center. */
    static ShoppingIslandGeometry.Box mediaBox(ShoppingIslandGeometry.Box viewport, boolean mini) {
        if (!mini) return new ShoppingIslandGeometry.Box(0, 0, viewport.width(), viewport.height());
        int height = Math.max(viewport.height(), Math.max(1, Math.round(viewport.width() * 4f / 3f)));
        return new ShoppingIslandGeometry.Box(0, (viewport.height() - height) / 2, viewport.width(), height);
    }

    static int scaledWidth(int startWidth, float factor) {
        if (!Float.isFinite(factor) || factor <= 0) return Math.max(1, startWidth);
        return Math.max(1, Math.round(Math.min(Integer.MAX_VALUE / 2f, Math.max(1, startWidth) * factor)));
    }
    private static int dp(int value, float density) { return Math.max(1, Math.round(value * Math.max(.1f, density))); }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(Math.max(min, max), value)); }
}
