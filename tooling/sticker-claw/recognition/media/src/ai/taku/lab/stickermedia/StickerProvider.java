package ai.taku.lab.stickermedia;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.*;

/** Source bytes never leave the app. Only handles for user-granted media yield PNGs. */
public final class StickerProvider extends ContentProvider {
    private static final String AUTH="ai.taku.lab.stickermedia";
    private static final String[] COLS={"handle","modified_ms","source_bytes","source_sha256","extension"};
    private static final Map<String,Entry> handles=new LinkedHashMap<>();
    private static final String TOKEN="[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    // Finish before the Assistant's 30s outer limit, including document IO and WebView startup.
    private static final MediaJobs<List<StickerTree.Ref>> listing=new MediaJobs<>("QUERY_BUSY",25_000);
    private static final MediaJobs<Parts> rendering=new MediaJobs<>("RENDER_BUSY",25_000);
    private static final class Entry {
        final StickerTree.Ref ref;
        final long issued=SystemClock.elapsedRealtime();
        final int uid;
        Entry(StickerTree.Ref ref,int uid){ this.ref=ref;this.uid=uid; }
    }
    static synchronized void forget(String kind) {
        handles.values().removeIf(e->e.ref.kind.equals(kind));
        listing.forget(kind);
        rendering.forget(kind);
    }
    private static synchronized void prune() {
        long now=SystemClock.elapsedRealtime();
        handles.values().removeIf(e->now-e.issued>=600000L);
    }
    private static synchronized String issue(StickerTree.Ref ref,int uid) {
        prune();
        while(handles.size()>=96)handles.remove(handles.keySet().iterator().next());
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
                && (!UserHandle.getUserHandleForUid(uid).equals(android.os.Process.myUserHandle())
                    || getContext().getPackageManager().checkSignatures(android.os.Process.SYSTEM_UID,uid)
                    !=android.content.pm.PackageManager.SIGNATURE_MATCH))
            throw new SecurityException("SYSTEM_CALLER_REQUIRED");
        if(!"content".equals(uri.getScheme())||!AUTH.equals(uri.getEncodedAuthority())||uri.getFragment()!=null)
            throw new IllegalArgumentException("BAD_URI");
        return uid;
    }
    @Override public boolean onCreate(){return true;}
    @Override public Cursor query(Uri u,String[] p,String sel,String[] args,String order){
        return query(u,p,sel,args,order,null);
    }
    @Override public Cursor query(Uri u,String[] p,String sel,String[] args,String order,CancellationSignal caller){
        int uid=check(u);
        if(caller!=null)caller.throwIfCanceled();
        if(p!=null||sel!=null||args!=null||order!=null)throw new IllegalArgumentException("USE_MEDIA_FILTERS");
        if("/grant".equals(u.getEncodedPath()) && u.getEncodedQuery()==null){
            long id=Binder.clearCallingIdentity();
            try{
                MatrixCursor rows=new MatrixCursor(new String[]{"kind","read_only"});
                for(String kind:List.of("stickers","images"))rows.addRow(new Object[]{kind, StickerTree.granted(getContext(),kind)?1:0});
                return rows;
            }finally{Binder.restoreCallingIdentity(id);}
        }
        if(u.getEncodedPath()!=null && u.getEncodedPath().matches("/jobs/"+TOKEN) && u.getEncodedQuery()==null){
            String job=u.getLastPathSegment();
            if(caller!=null)caller.setOnCancelListener(()->listing.cancel(uid,job));
            try{return collect(uid,job);}
            catch(IOException e){throw new IllegalStateException(MediaJobs.message(e));}
        }
        if(!"/media".equals(u.getEncodedPath()))throw new IllegalArgumentException("USE_MEDIA_FILTERS");
        Map<String,String> values=new HashMap<>();
        for(String k:u.getQueryParameterNames()){
            if(u.getQueryParameters(k).size()!=1)throw new IllegalArgumentException("DUPLICATE_KEY");
            values.put(k,u.getQueryParameter(k));
        }
        MediaScope q=new MediaScope(values);
        StickerTree.Documents docs=StickerTree.documents(getContext());
        try {
            String job=listing.start(uid,q.kind,null,docs::cancel,
                    deadline->StickerTree.list(docs,q,deadline));
            if(caller!=null)caller.setOnCancelListener(()->listing.cancel(uid,job));
            return pending(job);
        } catch(IOException e){throw new IllegalStateException(MediaJobs.message(e));}
    }

    private static MatrixCursor pending(String job) {
        MatrixCursor rows=new MatrixCursor(new String[]{"job"});
        rows.addRow(new Object[]{job});
        return rows;
    }

    private void requireGrant(String kind) {
        long id=Binder.clearCallingIdentity();
        try{StickerTree.require(getContext(),kind);}
        finally{Binder.restoreCallingIdentity(id);}
    }

    private Cursor collect(int uid,String job) throws IOException {
        List<StickerTree.Ref> refs=listing.poll(uid,job,null);
        if(refs==null)return pending(job);
        if(!refs.isEmpty())requireGrant(refs.get(0).kind);
        synchronized(StickerProvider.class){
            // Revoke and collection share this lock. Never issue handles for a discarded result.
            if(!listing.cancel(uid,job))throw new FileNotFoundException("MEDIA_JOB_EXPIRED");
            MatrixCursor rows=new MatrixCursor(COLS);
            for(StickerTree.Ref ref:refs) {
                String ext=ref.docId.substring(ref.docId.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
                rows.addRow(new Object[]{issue(ref,uid),ref.modified,ref.size,ref.hash,ext});
            }
            return rows;
        }
    }

    // Only the system can collect decoded bytes. Bind every chunk to both the handle and render.
    private static final int PART_BYTES=32768;
    private static final class Parts {
        final byte[] bytes;
        int offset;
        Parts(byte[] bytes){this.bytes=bytes;}
    }

    private static Bundle pendingPart(String job) {
        Bundle reply=new Bundle();
        reply.putString("job",job);
        return reply;
    }

    private static synchronized Bundle take(int uid,String job,String key,StickerTree.Ref ref,int offset)
            throws FileNotFoundException {
        if(lookup(key,uid)!=ref)throw new FileNotFoundException("HANDLE_EXPIRED");
        Parts parts=rendering.poll(uid,job,key);
        if(parts==null || offset!=parts.offset || offset>=parts.bytes.length)
            throw new FileNotFoundException("PNG_TRANSFER_EXPIRED");
        int end=Math.min(parts.bytes.length,offset+PART_BYTES);
        Bundle reply=new Bundle();
        reply.putInt("offset",offset);
        reply.putInt("size",parts.bytes.length);
        reply.putByteArray("part",Arrays.copyOfRange(parts.bytes,offset,end));
        parts.offset=end;
        if(end==parts.bytes.length)rendering.cancel(uid,job);
        return reply;
    }

    private byte[] render(int uid,String key,StickerTree.Ref ref,StickerTree.Documents docs,
            MediaJobs.Deadline deadline) throws IOException {
        Context context=getContext();
        if(lookup(key,uid)!=ref)throw new FileNotFoundException("HANDLE_EXPIRED");
        byte[] source=ref.data(docs,deadline);
        deadline.check();
        byte[] png=FrameExtractor.convert(context,source);
        deadline.check();
        if(png.length<57 || png.length>2097152)throw new FileNotFoundException("BAD_PNG_SIZE");
        StickerTree.require(context,ref.kind);
        if(lookup(key,uid)!=ref)throw new FileNotFoundException("HANDLE_EXPIRED");
        return png;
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
        if("cancel".equals(method) && arg!=null && arg.matches(TOKEN) && (extras==null||extras.isEmpty())){
            check(Uri.parse("content://"+AUTH));
            Bundle out=new Bundle();
            synchronized(StickerProvider.class){
                out.putBoolean("cancelled",listing.cancel(uid,arg)||rendering.cancel(uid,arg));
            }
            return out;
        }
        if(uid!=android.os.Process.SYSTEM_UID)throw new SecurityException("SYSTEM_CALLER_REQUIRED");
        if(!"pngPart".equals(method) || arg==null || !arg.matches(TOKEN) || extras==null)
            throw new IllegalArgumentException("BAD_PART_REQUEST");
        String job=extras.getString("job");
        int at=extras.getInt("offset",-1);
        if(at<0 || at>=2097152 || at%PART_BYTES!=0)throw new IllegalArgumentException("BAD_PART_OFFSET");
        if(job==null ? extras.size()!=1 || at!=0 : extras.size()!=2 || !job.matches(TOKEN))
            throw new IllegalArgumentException("BAD_PART_REQUEST");
        try {
            StickerTree.Ref ref=lookup(arg,uid);
            if(job==null){
                StickerTree.Documents docs=StickerTree.documents(getContext());
                return pendingPart(rendering.start(uid,ref.kind,arg,docs::cancel,
                        deadline->new Parts(render(uid,arg,ref,docs,deadline))));
            }
            if(at==0 && rendering.poll(uid,job,arg)==null)return pendingPart(job);
            requireGrant(ref.kind);
            return take(uid,job,arg,ref,at);
        } catch(IOException error){throw new IllegalStateException(MediaJobs.message(error));}
    }

    private static void failPipe(ParcelFileDescriptor writer,String error) {
        try{writer.closeWithError(error);}catch(IOException ignored){}
    }

    @Override public ParcelFileDescriptor openFile(Uri u,String mode) throws FileNotFoundException {
        return openFile(u,mode,null);
    }

    @Override public ParcelFileDescriptor openFile(Uri u,String mode,CancellationSignal caller)
            throws FileNotFoundException {
        int uid=check(u);
        if(!"r".equals(mode)||u.getEncodedQuery()!=null||u.getEncodedPath()==null||
                !u.getEncodedPath().matches("/png/"+TOKEN))throw new FileNotFoundException("BAD_READ");
        if(caller!=null)caller.throwIfCanceled();
        String key=u.getLastPathSegment();
        StickerTree.Ref ref=lookup(key,uid);
        StickerTree.Documents docs=StickerTree.documents(getContext());
        ParcelFileDescriptor[] pipe;
        try{pipe=ParcelFileDescriptor.createReliablePipe();}
        catch(IOException e){throw new FileNotFoundException("PIPE_UNAVAILABLE");}
        try{
            String job=rendering.start(uid,ref.kind,key,()->{
                failPipe(pipe[1],"MEDIA_CANCELLED");
                docs.cancel();
            },deadline->{
                try{
                    byte[] png=render(uid,key,ref,docs,deadline);
                    deadline.check();
                    OutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]);
                    out.write(png);
                    deadline.check();
                    out.close();
                }catch(IOException|RuntimeException e){failPipe(pipe[1],MediaJobs.message(e));}
                return null;
            });
            if(caller!=null)caller.setOnCancelListener(()->rendering.cancel(uid,job));
            return pipe[0];
        }catch(FileNotFoundException|RuntimeException e){
            try{pipe[0].close();}catch(IOException ignored){}
            try{pipe[1].close();}catch(IOException ignored){}
            throw e;
        }
    }
    @Override public String getType(Uri u){check(u);return ("/media".equals(u.getPath()) || u.getEncodedPath()!=null && u.getEncodedPath().matches("/jobs/"+TOKEN))?"vnd.android.cursor.dir/sticker":"image/png";}
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException("READ_ONLY");}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException("READ_ONLY");}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException("READ_ONLY");}
}
