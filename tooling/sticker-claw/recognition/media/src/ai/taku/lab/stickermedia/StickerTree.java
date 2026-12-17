package ai.taku.lab.stickermedia;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.util.*;

/** Only two exact external-storage document trees. Existing user grants are mandatory. */
final class StickerTree {
    static final String AUTH="com.android.externalstorage.documents";
    static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final String[] FIELDS={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,Document.COLUMN_MIME_TYPE};
    static String root(String kind) { return MediaScope.root(kind); }
    static Uri tree(String kind) { return DocumentsContract.buildTreeDocumentUri(AUTH,root(kind)); }
    static boolean granted(Context c,String kind) {
        Uri target=tree(kind);
        for(UriPermission p:c.getContentResolver().getPersistedUriPermissions())
            if (p.isReadPermission() && target.equals(p.getUri()))return true;
        return false;
    }
    static synchronized void grant(Context c,String kind,Uri result) throws IOException {
        if (!tree(kind).equals(result))throw new IOException("CHOOSE_EXACT_FOLDER");
        try { c.getContentResolver().takePersistableUriPermission(result,READ); }
        catch(SecurityException e){ throw new IOException("USER_GRANT_REQUIRED"); }
        if(!granted(c,kind))throw new IOException("GRANT_NOT_PERSISTED");
    }
    static synchronized void revoke(Context c,String kind) throws IOException {
        try { if(granted(c,kind))c.getContentResolver().releasePersistableUriPermission(tree(kind),READ); }
        catch(SecurityException e){throw new IOException("REVOKE_FAILED");}
        StickerProvider.forget(kind);
        if(granted(c,kind))throw new IOException("REVOKE_FAILED");
    }
    static void require(Context c,String kind) {
        if(!granted(c,kind))throw new SecurityException("STICKER_GRANT_REQUIRED");
    }
    static final class Ref {
        final String kind, docId;
        final long modified, size;
        String hash;
        Ref(String k,String id,long m,long s){kind=k;docId=id;modified=m;size=s;}
        byte[] data(Context c) throws IOException {
            require(c,kind);
            Uri file=DocumentsContract.buildDocumentUriUsingTree(tree(kind),docId);
            try(InputStream stream=c.getContentResolver().openInputStream(file)) {
                byte[] data=MediaScope.read(stream,size);
                if(hash!=null && !hash.equals(MediaScope.sha(data)))throw new IOException("SOURCE_CHANGED");
                return data;
            }
        }
    }
    // Examine only metadata while choosing the most recent window. Do not open any
    // input until N, the applicable time span and total byte bounds have all been applied.
    private static final Comparator<Ref> NEWEST=Comparator.comparingLong((Ref r)->r.modified)
        .thenComparing(r->r.docId).reversed();
    static void appendLatest(List<Ref> rows, Ref incoming, int limit,boolean recent) {
        int index=Collections.binarySearch(rows,incoming,NEWEST);
        if(index>=0 || -index-1>=limit)return;
        rows.add(-index-1,incoming);
        if(rows.size()>limit)rows.remove(limit);
        if(recent)return;
        long upper=rows.get(0).modified;
        while(upper-rows.get(rows.size()-1).modified>=3600000L)rows.remove(rows.size()-1);
    }

    static List<Ref> list(Context c, MediaScope q) throws IOException {
        require(c,q.kind);
        String folder=root(q.kind);
        List<String> folders=new ArrayList<>();
        folders.add(folder);
        List<Ref> rows=new ArrayList<>();
        long total=0;
        for(int i=0;i<folders.size();i++){
            String parent=folders.get(i);
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree(q.kind),parent);
            try(Cursor cur=c.getContentResolver().query(children,FIELDS,null,null,null)) {
                if(cur==null)throw new IOException("FOLDER_UNAVAILABLE");
                while(cur.moveToNext()){
                    String id=cur.getString(0);
                    if(Document.MIME_TYPE_DIR.equals(cur.getString(3))){
                        if(i==0 && (folder+"/Sent").equals(id) && folders.size()==1)folders.add(id);
                        continue;
                    }
                    long size=cur.getLong(1), time=cur.getLong(2);
                    if(!q.accepts(id,time,size) || !parent.equals(id.substring(0,id.lastIndexOf('/'))))continue;
                    Ref ref=new Ref(q.kind,id,time,size);
                    if(q.latest>0)appendLatest(rows,ref,q.latest,q.recent);
                    else {
                        MediaScope.budget(total+=size,rows.size()+1);
                        rows.add(ref);
                    }
                }
            }
        }
        if(q.latest>0)for(Ref ref:rows)MediaScope.budget(total+=ref.size,rows.size());
        else rows.sort(Comparator.comparingLong((Ref r)->r.modified).reversed().thenComparing(r->r.docId));
        for(Ref ref:rows)ref.hash=MediaScope.sha(ref.data(c));
        return rows;
    }
}
