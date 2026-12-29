package android.app;
import java.io.InputStream;
import android.graphics.Rect;
public final class WallpaperManager {
    public int home=1,lock=-1,writes;public boolean allowed=true,supported=true,mismatch;
    public boolean isWallpaperSupported(){return supported;}
    public boolean isSetWallpaperAllowed(){return allowed;}
    public int getDesiredMinimumWidth(){return 128;}
    public int getDesiredMinimumHeight(){return 256;}
    public int getWallpaperId(int flags){return flags==1?home:lock;}
    public WallpaperInfo getWallpaperInfo(){return null;}
    public WallpaperColors getWallpaperColors(int flags){return null;}
    public int setStream(InputStream bytes,Rect crop,boolean backup,int flags)throws java.io.IOException{
        if(bytes.readAllBytes().length==0)throw new AssertionError("Empty wallpaper");writes++;
        if(!mismatch){if((flags&1)!=0)home=10+writes;if((flags&2)!=0)lock=10+writes;}
        return 10+writes;
    }
}
