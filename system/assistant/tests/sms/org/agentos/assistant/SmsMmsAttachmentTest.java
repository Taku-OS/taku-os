package org.agentos.assistant;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import javax.imageio.ImageIO;
public final class SmsMmsAttachmentTest {
    static int checks;
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    interface Work{void run()throws Exception;}
    static void fails(String code,Work work)throws Exception{
        try{work.run();throw new AssertionError(code);}catch(IllegalArgumentException|IllegalStateException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    static final class Resolver extends ContentResolver {
        byte[] bytes;Object[] row;int reads,queries;boolean disappear,changeAfterRead;
        Resolver(byte[] bytes){this.bytes=bytes;row=new Object[]{7L,"Photo.png","image/png",(long)bytes.length,0,0};}
        @Override public Cursor query(Uri uri,String[] p,String s,String[] a,String sort){
            check(uri.toString().equals("content://media/external/images/media/7"),"Exact Images URI");queries++;
            if(changeAfterRead&&reads>0)row[5]=1;
            return (Cursor)Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(o,m,v)->switch(m.getName()){
                case "moveToFirst"->!disappear;case "moveToNext"->false;case "getString"->row[(int)v[0]];case "getInt"->((Number)row[(int)v[0]]).intValue();case "getLong"->((Number)row[(int)v[0]]).longValue();case "close"->null;default->throw new AssertionError(m);});
        }
        @Override public InputStream openInputStream(Uri uri){reads++;return new ByteArrayInputStream(bytes);}
        @Override public OutputStream openOutputStream(Uri uri){throw new AssertionError("Read-only");}
        @Override public Uri insert(Uri uri,ContentValues v){throw new AssertionError("Read-only");}
        @Override public int update(Uri uri,ContentValues v,String s,String[] a){throw new AssertionError("Read-only");}
        @Override public int delete(Uri uri,String s,String[] a){throw new AssertionError("Read-only");}
    }
    public static void main(String[] ignored)throws Exception{
        ByteArrayOutputStream out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(12,8,BufferedImage.TYPE_INT_RGB),"png",out);byte[] bytes=out.toByteArray();
        Resolver valid=new Resolver(bytes);var image=SmsMmsAttachment.read(valid,7);
        check(image.width()==12&&image.height()==8&&image.bytes().length==bytes.length&&valid.queries==2&&valid.reads==1,"Bounds and exact bytes verified before/after snapshot");
        check(image.sha256().equals(SmsMmsAttachment.digest(bytes)),"Digest matches bytes sent");
        valid.row[1] = "private-new-name.png";
        var renamed = SmsMmsAttachment.read(valid, 7);
        SmsMmsAttachment.verify(renamed, image.sha256());
        check(image.metadata().getString("displayName").equals("image.png")
                && renamed.displayName().equals(image.displayName()), "Rename cannot change the approved outgoing filename");
        SmsMmsPduTest.decode("caption", renamed.bytes(), renamed.mimeType(), renamed.displayName());
        for(int flag:new int[]{4,5}){Resolver r=new Resolver(bytes);r.row[flag]=1;fails("MEDIA_NOT_FOUND",()->SmsMmsAttachment.read(r,7));check(r.reads==0,"Pending/trash rejected before read");}
        Resolver missing=new Resolver(bytes);missing.disappear=true;fails("MEDIA_NOT_FOUND",()->SmsMmsAttachment.read(missing,7));
        for(long size:new long[]{0,1_048_577L}){Resolver r=new Resolver(bytes);r.row[3]=size;fails("MMS_MEDIA_TOO_LARGE",()->SmsMmsAttachment.read(r,7));check(r.reads==0,"Bounded metadata before opening image");}
        Resolver badType=new Resolver(bytes);badType.row[2]="video/mp4";fails("MMS_MEDIA_UNSUPPORTED",()->SmsMmsAttachment.read(badType,7));
        Resolver mismatch=new Resolver(bytes);mismatch.row[2]="image/jpeg";fails("INVALID_MEDIA",()->SmsMmsAttachment.read(mismatch,7));
        Resolver broken=new Resolver(new byte[]{1,2,3});fails("INVALID_MEDIA",()->SmsMmsAttachment.read(broken,7));
        Resolver sizeChanged=new Resolver(bytes);sizeChanged.row[3]=(long)bytes.length-1;fails("MEDIA_CHANGED",()->SmsMmsAttachment.read(sizeChanged,7));
        Resolver tooLarge=new Resolver(new byte[1_048_577]);tooLarge.row[3]=100L;fails("MMS_MEDIA_TOO_LARGE",()->SmsMmsAttachment.read(tooLarge,7));
        Resolver trashedWhileReading=new Resolver(bytes);trashedWhileReading.changeAfterRead=true;fails("MEDIA_CHANGED",()->SmsMmsAttachment.read(trashedWhileReading,7));
        out.reset();BufferedImage changed=new BufferedImage(12,8,BufferedImage.TYPE_INT_RGB);changed.setRGB(1,1,0xff0000);ImageIO.write(changed,"png",out);
        var reloaded=SmsMmsAttachment.read(new Resolver(out.toByteArray()),7);
        fails("MEDIA_CHANGED",()->SmsMmsAttachment.verify(reloaded,image.sha256()));
        System.out.println("SmsMmsAttachmentTest: "+checks+" checks passed (no carrier/device)");
    }
}
