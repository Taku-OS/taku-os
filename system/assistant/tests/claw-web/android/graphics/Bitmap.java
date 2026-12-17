package android.graphics;
import java.awt.image.BufferedImage;
import java.io.*;
import javax.imageio.*;
import javax.imageio.stream.*;
public class Bitmap {
    final BufferedImage b;
    public enum CompressFormat { PNG,JPEG }
    public enum Config { ARGB_8888 }
    public static Bitmap createBitmap(int w,int h,Config c){return new Bitmap(new BufferedImage(w,h,2));}
    Bitmap(BufferedImage b){this.b=b;}
    public boolean hasAlpha(){return b.getColorModel().hasAlpha();}
    public boolean compress(CompressFormat c,int q, OutputStream out) throws IOException {
        if (c==CompressFormat.PNG) return ImageIO.write(b,"png",out);
        var writer=ImageIO.getImageWritersByFormatName("jpeg").next();
        try(var ios=new MemoryCacheImageOutputStream(out)){
            writer.setOutput(ios);var p=writer.getDefaultWriteParam();p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(q/100f); writer.write(null,new IIOImage(b,null,null),p);
        } finally {writer.dispose();}
        return true;
    }
    public void recycle(){b.flush();}
}
