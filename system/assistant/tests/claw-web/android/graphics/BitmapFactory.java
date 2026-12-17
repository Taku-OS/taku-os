package android.graphics;
import java.io.*;
import javax.imageio.*;
import javax.imageio.stream.*;
public class BitmapFactory {
    public static class Options { public int inSampleSize=1,outWidth,outHeight; public boolean inScaled,inJustDecodeBounds; }
    public static Bitmap decodeByteArray(byte[] data,int offset,int len,Options o)throws IOException{
        try(var input=new MemoryCacheImageInputStream(new ByteArrayInputStream(data,offset,len))){
            var r=ImageIO.getImageReaders(input).next();
            try {r.setInput(input);o.outWidth=r.getWidth(0); o.outHeight=r.getHeight(0);
                if (o.inJustDecodeBounds) return null;
                var p=r.getDefaultReadParam(); p.setSourceSubsampling(o.inSampleSize,o.inSampleSize,0,0);
                return new Bitmap(r.read(0,p));
            } finally {r.dispose();}
        }
    }
}
