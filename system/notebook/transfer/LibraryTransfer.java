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
        }else if(!"status".equals(method))throw new IllegalArgumentException(method);
        var result=new Bundle();
        result.putBoolean("done",state.getBoolean("done",false));
        return result;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        if(state().getBoolean("done",false)||!"r".equals(mode)||!"/catalog".equals(uri.getPath()))
            throw new FileNotFoundException("No pending Notebook transfer");
        final ParcelFileDescriptor[] pipe;
        try{pipe=ParcelFileDescriptor.createPipe();}
        catch(IOException e){throw new FileNotFoundException(e.getMessage());}
        worker.execute(()->{
            File base=new File(getContext().getNoBackupFilesDir(),"notebook");
            try(var out=new DataOutputStream(new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])))){
                if(base.isDirectory()){
                    for(String name:new String[]{"catalog.db","catalog.db-journal","catalog.db-wal"})
                        writeFile(base,name,out);
                    File[] folders=base.listFiles(File::isDirectory);
                    if(folders==null)throw new IOException("Could not enumerate saved items");
                    for(File item:folders){
                        if(!item.getName().matches("[0-9a-f]{64}"))continue;
                        writeFile(base,item.getName()+"/original",out);
                        writeFile(base,item.getName()+"/entry.json",out);
                    }
                }
                out.writeUTF("");
            }catch(IOException e){android.util.Log.e("NotebookTransfer","Transfer interrupted",e);}
        });
        return pipe[0];
    }
    private static void writeFile(File base,String name,DataOutputStream out)throws IOException{
        File file=new File(base,name);
        if(!file.isFile())return;
        out.writeUTF(name);
        out.writeLong(file.length());
        Files.copy(file.toPath(),out);
    }
    @Override public String getType(Uri u){return "application/octet-stream";}
    @Override public Cursor query(Uri u,String[] p,String s,String[] a,String o){throw new UnsupportedOperationException();}
    @Override public Uri insert(Uri u,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri u,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int delete(Uri u,String s,String[] a){throw new UnsupportedOperationException();}
}
