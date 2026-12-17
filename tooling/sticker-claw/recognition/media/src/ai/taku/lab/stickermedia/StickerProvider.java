package ai.taku.lab.stickermedia;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Source bytes never leave the app. Only handles for user-granted media yield PNGs. */
public final class StickerProvider extends ContentProvider {
    private static final String AUTH="ai.taku.lab.stickermedia";
    private static final String[] COLS={"handle","modified_ms","source_bytes","source_sha256","extension"};
    private static final Map<String,Entry> handles=new LinkedHashMap<>();
    private static final AtomicBoolean rendering=new AtomicBoolean();
    private static final AtomicBoolean listing=new AtomicBoolean();
    private static final class Entry {
        final StickerTree.Ref ref;
        final long issued=SystemClock.elapsedRealtime();
        final int uid;
        Entry(StickerTree.Ref ref,int uid){ this.ref=ref;this.uid=uid; }
    }
    static synchronized void forget(String kind) {
        handles.values().removeIf(e->e.ref.kind.equals(kind));
        if(parts!=null && parts.ref.kind.equals(kind))parts=null;
    }
    private static synchronized void prune() {
        long now=SystemClock.elapsedRealtime();
        handles.values().removeIf(e->now-e.issued>=600000L);
        while(handles.size()>96)handles.remove(handles.keySet().iterator().next());
    }
    private static synchronized String issue(StickerTree.Ref ref,int uid) {
        prune();
        String key=UUID.randomUUID().toString();
        handles.put(key,new Entry(ref,uid));return key;
    }
    private static synchronized StickerTree.Ref lookup(String key,int uid) throws FileNotFoundException {
        prune();
        Entry e=handles.get(key);
        if(e==null||uid!=e.uid)throw new FileNotFoundException("HANDLE_EXPIRED");
        return e.ref;
    }
    private int check(Uri uri){
        int uid=Binder.getCallingUid();
        if(uid!=android.os.Process.SHELL_UID && uid!=android.os.Process.SYSTEM_UID && uid!=0 && uid!=android.os.Process.myUid()
                && getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID,uid)
                    !=android.content.pm.PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("SYSTEM_CALLER_REQUIRED");
        if(!"content".equals(uri.getScheme())||!AUTH.equals(uri.getAuthority())||uri.getFragment()!=null)
            throw new IllegalArgumentException("BAD_URI");
        return uid;
    }
    @Override public boolean onCreate(){return true;}
    @Override public Cursor query(Uri u,String[] p,String sel,String[] args,String order){
        int uid=check(u);
        if("/grant".equals(u.getEncodedPath()) && u.getEncodedQuery()==null && p==null && sel==null && args==null && order==null){
            long id=Binder.clearCallingIdentity();
            try{
                MatrixCursor rows=new MatrixCursor(new String[]{"kind","read_only"});
                for(String kind:List.of("stickers","images"))rows.addRow(new Object[]{kind, StickerTree.granted(getContext(),kind)?1:0});
                return rows;
            }finally{Binder.restoreCallingIdentity(id);}
        }
        if(!"/media".equals(u.getEncodedPath())||p!=null||sel!=null||args!=null||order!=null)throw new IllegalArgumentException("USE_MEDIA_FILTERS");
        Map<String,String> values=new HashMap<>();
        for(String k:u.getQueryParameterNames()){
            if(u.getQueryParameters(k).size()!=1)throw new IllegalArgumentException("DUPLICATE_KEY");
            values.put(k,u.getQueryParameter(k));
        }
        MediaScope q=new MediaScope(values);
        if(!listing.compareAndSet(false,true))throw new IllegalStateException("QUERY_BUSY");
        long id=Binder.clearCallingIdentity();
        try{
            MatrixCursor rows=new MatrixCursor(COLS);
            for(StickerTree.Ref ref:StickerTree.list(getContext(),q)) {
                String ext=ref.docId.substring(ref.docId.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
                rows.addRow(new Object[]{issue(ref,uid),ref.modified,ref.size,ref.hash,ext});
            }
            return rows;
        }catch(IOException e){throw new IllegalStateException("MEDIA_READ_FAILED");}
        finally{Binder.restoreCallingIdentity(id);listing.set(false);}
    }
    // System Assistant can consume a bounded PNG without receiving an app-private file descriptor.
    // One in-memory transfer at a time. No original sticker bytes or paths are returned.
    private static final int PART_BYTES=32768;
    private static final long PART_TTL_MS=30000L;
    private static Parts parts;
    private static final class Parts {
        final String key;
        final StickerTree.Ref ref;
        final byte[] bytes;
        final long until=SystemClock.elapsedRealtime()+PART_TTL_MS;
        int offset;
        Parts(String key,StickerTree.Ref ref,byte[] bytes){this.key=key;this.ref=ref;this.bytes=bytes;}
    }
    private static synchronized void expire(String key) {
        if(parts!=null && key.equals(parts.key) && SystemClock.elapsedRealtime()>=parts.until)parts=null;
    }

    private static synchronized Bundle take(String key,StickerTree.Ref ref,int offset,byte[] first)
            throws FileNotFoundException {
        if(lookup(key,android.os.Process.SYSTEM_UID)!=ref)throw new FileNotFoundException("HANDLE_EXPIRED");
        if(first!=null) {
            if(first.length<57 || first.length>2097152)throw new FileNotFoundException("BAD_PNG_SIZE");
            parts=new Parts(key,ref,first);
            new Handler(Looper.getMainLooper()).postDelayed(()->expire(key),PART_TTL_MS);
        }
        expire(key);
        if(parts==null || !key.equals(parts.key) || ref!=parts.ref || offset!=parts.offset || offset>=parts.bytes.length)
            throw new FileNotFoundException("PNG_TRANSFER_EXPIRED");
        int end=Math.min(parts.bytes.length,offset+PART_BYTES);
        Bundle reply=new Bundle();
        reply.putInt("offset",offset);
        reply.putInt("size",parts.bytes.length);
        reply.putByteArray("part",Arrays.copyOfRange(parts.bytes,offset,end));
        parts.offset=end;
        if(end==parts.bytes.length)parts=null;
        return reply;
    }

    @Override public Bundle call(String method,String arg,Bundle extras) {
        int uid=Binder.getCallingUid();
        if("revoke".equals(method) && ("stickers".equals(arg)||"images".equals(arg)) && (extras==null||extras.isEmpty())){
            check(Uri.parse("content://"+AUTH+"/grant"));
            long id=Binder.clearCallingIdentity();
            try{
                StickerTree.revoke(getContext(),arg);
                Bundle out=new Bundle();
                out.putBoolean("revoked",!StickerTree.granted(getContext(),arg));
                return out;
            }catch(IOException ex){throw new IllegalStateException("REVOKE_FAILED");}
            finally{Binder.restoreCallingIdentity(id);}
        }
        if(uid!=android.os.Process.SYSTEM_UID)throw new SecurityException("SYSTEM_CALLER_REQUIRED");
        if(!"pngPart".equals(method) || arg==null || !arg.matches("[0-9a-f-]{36}")
                || extras==null || extras.size()!=1)throw new IllegalArgumentException("BAD_PART_REQUEST");
        int at=extras.getInt("offset",-1);
        if(at<0 || at>=2097152 || at%PART_BYTES!=0)throw new IllegalArgumentException("BAD_PART_OFFSET");
        if(!rendering.compareAndSet(false,true))throw new IllegalStateException("RENDER_BUSY");
        long id=Binder.clearCallingIdentity();
        try {
            StickerTree.Ref ref=lookup(arg,uid);
            Context context=getContext();
            StickerTree.require(context,ref.kind);
            byte[] first=at==0?FrameExtractor.convert(context,ref.data(context)):null;
            StickerTree.require(context,ref.kind);
            return take(arg,ref,at,first);
        } catch(IOException error) {
            String m=error.getMessage();
            throw new IllegalStateException(m!=null && m.matches("[A-Z_]{3,60}")?m:"MEDIA_DECODE_FAILED");
        } finally {
            Binder.restoreCallingIdentity(id);
            rendering.set(false);
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri u,String mode) throws FileNotFoundException {
        int uid=check(u);
        if(!"r".equals(mode)||u.getEncodedQuery()!=null||u.getEncodedPath()==null||
                !u.getEncodedPath().matches("/png/[a-f0-9-]{36}"))throw new FileNotFoundException("BAD_READ");
        StickerTree.Ref ref=lookup(u.getLastPathSegment(),uid);
        if(!rendering.compareAndSet(false,true))throw new FileNotFoundException("RENDER_BUSY");
        long id=Binder.clearCallingIdentity();
        try{
            Context c=getContext();
            byte[] bytes=ref.data(c);
            byte[] png=FrameExtractor.convert(c,bytes);
            StickerTree.require(c,ref.kind);
            if(ref!=lookup(u.getLastPathSegment(),uid))throw new FileNotFoundException("HANDLE_EXPIRED");
            File f=File.createTempFile("still",".png",c.getCacheDir());
            try{
                try(FileOutputStream out=new FileOutputStream(f)){out.write(png);}
                return ParcelFileDescriptor.open(f,ParcelFileDescriptor.MODE_READ_ONLY);
            }finally{f.delete();}
        }catch(IOException e){
            String m=e.getMessage();
            throw new FileNotFoundException(m!=null&&m.matches("[A-Z_]{3,60}")?m:"MEDIA_DECODE_FAILED");
        }finally{Binder.restoreCallingIdentity(id);rendering.set(false);}
    }
    @Override public String getType(Uri u){check(u);return "/media".equals(u.getPath())?"vnd.android.cursor.dir/sticker":"image/png";}
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException("READ_ONLY");}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException("READ_ONLY");}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException("READ_ONLY");}
}
