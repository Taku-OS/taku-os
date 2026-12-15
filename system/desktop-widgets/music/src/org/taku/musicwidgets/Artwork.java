package org.taku.musicwidgets;
import android.content.Context;
import android.graphics.*;
import android.media.*;
import android.net.Uri;
import android.util.Size;
final class Artwork {
 static Bitmap cover(Context c,MediaMetadata meta){if(meta==null)return null;for(String k:new String[]{MediaMetadata.METADATA_KEY_ALBUM_ART,MediaMetadata.METADATA_KEY_ART,MediaMetadata.METADATA_KEY_DISPLAY_ICON}){Bitmap b=meta.getBitmap(k);if(b!=null&&!b.isRecycled())return scale(b,520);}
 Uri u=meta.getDescription().getIconUri();if(u!=null&&"content".equals(u.getScheme()))try{return c.getContentResolver().loadThumbnail(u,new Size(480,480),null);}catch(Exception ignored){}return null;}
 static Bitmap scale(Bitmap b,int max){int w=b.getWidth(),h=b.getHeight();float f=Math.min(1f,max/(float)Math.max(1,Math.max(w,h)));if(b.getConfig()==Bitmap.Config.HARDWARE)b=b.copy(Bitmap.Config.ARGB_8888,false);return f<1?Bitmap.createScaledBitmap(b,Math.max(1,Math.round(w*f)),Math.max(1,Math.round(h*f)),true):b;}
 static int tone(Bitmap b){if(b==null)return 0xff52535c;int best=0xff52535c;float score=-1;float[] h=new float[3];for(int y=1;y<9;y++)for(int x=1;x<9;x++){int px=b.getPixel(b.getWidth()*x/10,b.getHeight()*y/10);Color.colorToHSV(px,h);float n=h[1]*(1-Math.abs(h[2]-.65f));if(n>score){best=px;score=n;}}return best;}
 static int mix(int a,int b,float t){return Color.rgb((int)(Color.red(a)*(1-t)+Color.red(b)*t),(int)(Color.green(a)*(1-t)+Color.green(b)*t),(int)(Color.blue(a)*(1-t)+Color.blue(b)*t));}
 static Bitmap background(int t){Bitmap b=Bitmap.createBitmap(200,100,Bitmap.Config.ARGB_8888);Canvas c=new Canvas(b);Paint p=new Paint(3);p.setShader(new RadialGradient(175,0,180,mix(0xff242328,t,.48f),0xff19191b,Shader.TileMode.CLAMP));c.drawRect(0,0,200,100,p);return b;}
 static Bitmap disc(Bitmap cover,int t){Bitmap b=Bitmap.createBitmap(320,320,Bitmap.Config.ARGB_8888);Canvas c=new Canvas(b);Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);int light=mix(0xfff4f4f5,t,.10f),mid=mix(0xff89898c,t,.12f);p.setShader(new SweepGradient(160,160,new int[]{mid,light,0xff58585d,mid,0xffededee,mid,0xff4d4c51,mid},null));c.drawCircle(160,160,157,p);p.setShader(null);p.setStyle(Paint.Style.STROKE);for(float r=106;r<157;r+=4.25f){p.setStrokeWidth(1.3f);p.setColor(0x90ffffff);c.drawCircle(160,160,r,p);p.setColor(0x46323236);c.drawCircle(160,160,r+1.4f,p);}p.setStyle(Paint.Style.FILL);p.setColor(0xff29292c);c.drawCircle(160,160,105.5f,p);if(cover!=null){BitmapShader sh=new BitmapShader(cover,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP);Matrix m=new Matrix();float f=212f/Math.min(cover.getWidth(),cover.getHeight());m.setScale(f,f);m.postTranslate(160-cover.getWidth()*f/2,160-cover.getHeight()*f/2);sh.setLocalMatrix(m);p.setColor(-1);p.setShader(sh);c.drawCircle(160,160,105,p);}else{p.setColor(mid);c.drawCircle(160,160,6,p);}return b;}
}
