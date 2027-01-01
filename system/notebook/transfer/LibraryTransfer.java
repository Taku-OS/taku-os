package org.agentos.notebook;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.file.Files;
import java.util.concurrent.Executors;

/**
 * Update-only replacement for the old package. It has no launcher, jobs, catalog
 * writers or original provider. The package update has stopped the old writers.
 *
 * The old library is plain text. Memory acknowledges only after its encrypted copy has been verified, so the
 * acknowledgement also removes this user's old files. Other users keep theirs until their own copy is verified.
 */
public final class LibraryTransfer extends ContentProvider {
    private final java.util.concurrent.ExecutorService worker=Executors.newSingleThreadExecutor();

    private SharedPreferences state(){
        if(!"org.agentos.memory".equals(getCallingPackage()))throw new SecurityException("Only Taku Memory can import");
        return getContext().getSharedPreferences("library-transfer",0);
    }
    @Override public boolean onCreate(){return true;}
    @Override public Bundle call(String method,String arg,Bundle extras){
        var state=state();
        if("complete".equals(method)){
            if(!state.edit().putBoolean("done",true).commit())throw new IllegalStateException("Transfer receipt failed");
            discard(library());
        }else if(!"status".equals(method))throw new IllegalArgumentException(method);
        var result=new Bundle();
        result.putInt("protocol", 2);
        result.putBoolean("done",state.getBoolean("done",false));
        // Also true for a user who moved before the receipt removed files; Memory then acknowledges again.
        result.putBoolean("plainCopy",library().exists());
        return result;
    }
    private File library(){return new File(getContext().getNoBackupFilesDir(),"notebook");}
    private static void discard(File file){
        File[] children=file.listFiles();
        if(children!=null)for(File child:children)discard(child);
        if(file.exists()&&!file.delete())android.util.Log.w("NotebookTransfer","Old library file remains");
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        if(state().getBoolean("done",false)||!"r".equals(mode))
            throw new FileNotFoundException("No pending Notebook transfer");
        File base = library();
        // The package update has stopped all catalog writers. A seekable descriptor lets
        // the receiver resume an interrupted file without streaming preceding originals.
        if (!"/inventory".equals(uri.getPath())) {
            String name = uri.getLastPathSegment();
            if (name == null || !name.matches("catalog[.]db(-journal|-wal)?|[0-9a-f]{64}/(original|entry[.]json)"))
                throw new FileNotFoundException("Unknown Notebook file");
            return ParcelFileDescriptor.open(new File(base, name), ParcelFileDescriptor.MODE_READ_ONLY);
        }
        final ParcelFileDescriptor[] pipe;
        try{pipe=ParcelFileDescriptor.createPipe();}
        catch(IOException e){throw new FileNotFoundException(e.getMessage());}
        worker.execute(()->{
            try(var out=new DataOutputStream(new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])))){
                if (base.exists()) {
                    for (String name : new String[]{"catalog.db", "catalog.db-journal", "catalog.db-wal"})
                        describe(base, name, out);
                    try (var folders = Files.newDirectoryStream(base.toPath())) {
                        for (var folder : folders) {
                            String id = folder.getFileName().toString();
                            if (!id.matches("[0-9a-f]{64}")) continue;
                            describe(base, id + "/original", out);
                            describe(base, id + "/entry.json", out);
                        }
                    }
                }
                out.writeUTF("");
            }catch(IOException e){android.util.Log.e("NotebookTransfer","Transfer interrupted",e);}
        });
        return pipe[0];
    }
    private static void describe(File base,String name,DataOutputStream out)throws IOException{
        File file=new File(base,name);
        if (Files.notExists(file.toPath())) return;
        if (!file.isFile()) throw new IOException("Unreadable Notebook file");
        out.writeUTF(name);
        out.writeLong(file.length());
    }
    @Override public String getType(Uri u){return "application/octet-stream";}
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o){throw new UnsupportedOperationException();}
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
