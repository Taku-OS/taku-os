package org.agentos.notebook;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Update-only replacement for the old package. It has no launcher, jobs, catalog
 * writers or original provider. The package update has stopped the old writers.
 *
 * The old library is plain text. "complete" only says that Memory has installed its copy. "sealed" says that the
 * encrypted library is in use and holds everything the manifest lists, and only that removes this user's old files.
 * Other users keep theirs until their own copy is verified.
 */
public final class LibraryTransfer extends ContentProvider {
    static final int PROTOCOL = 4;
    private static final int LAST_PLAIN_VERSION = 8;
    private static final String ENTRY_ID = "[0-9a-f]{64}";
    private static final String[] CATALOG = {"catalog.db", "catalog.db-journal", "catalog.db-wal"};
    /** Places and arrival times the old app derived from saved items, in plain text. Memory computes them again. */
    private static final String[] DERIVED = {"notebook_resolved_places", "notebook_arrival_intents"};

    private SharedPreferences state(){
        if(!"org.agentos.memory".equals(getCallingPackage()))throw new SecurityException("Only Taku Memory can import");
        return getContext().getSharedPreferences("library-transfer",0);
    }
    @Override public boolean onCreate(){return true;}
    @Override public synchronized Bundle call(String method,String arg,Bundle extras){
        var state=state();
        switch(method){
            case "status" -> { }
            case "complete" -> record(state,"done");
            // Once given, the receipt stands: whatever an interrupted clean-up left needs no second proof.
            case "sealed" -> { if(!state.getBoolean("sealed",false))seal(state,arg); }
            default -> throw new IllegalArgumentException(method);
        }
        clean(state);
        var result=new Bundle();
        result.putInt("protocol", PROTOCOL);
        result.putBoolean("done",state.getBoolean("done",false));
        result.putBoolean("sealed",state.getBoolean("sealed",false));
        // Also true for a user who moved before there was a second receipt. Memory checks again.
        String[] kept=library().list();
        result.putBoolean("plainCopy",kept!=null&&kept.length>0);
        return result;
    }
    /** @param manifest digest of the manifest Memory has checked its library against */
    private void seal(SharedPreferences state,String manifest){
        if(!state.getBoolean("done",false))throw new IllegalStateException("Transfer is not complete");
        try{
            if(manifest==null||!manifest.equals(digest(manifest())))throw new IllegalStateException("NOTEBOOK_MANIFEST_MISMATCH");
        }catch(IOException unreadable){throw new IllegalStateException("NOTEBOOK_MANIFEST_UNAVAILABLE",unreadable);}
        record(state,"sealed");
    }
    private static void record(SharedPreferences state,String receipt){
        if(!state.edit().putBoolean(receipt,true).commit())throw new IllegalStateException("Transfer receipt failed");
    }
    /** Everything this user's receipts allow to go, and nothing else. Runs on every call, so an interrupted one is finished. */
    private void clean(SharedPreferences state){
        discard(scratch());
        if(state.getBoolean("done",false))for(String name:DERIVED)getContext().deleteSharedPreferences(name);
        if(state.getBoolean("sealed",false))discard(library());
    }
    private File library(){return new File(getContext().getNoBackupFilesDir(),"notebook");}
    private File scratch(){return new File(getContext().getNoBackupFilesDir(),"manifest-catalog");}
    private static void discard(File file){
        File[] children=file.listFiles();
        if(children!=null)for(File child:children)discard(child);
        if(file.exists()&&!file.delete())android.util.Log.w("NotebookTransfer","Old library file remains");
    }

    private static String digest(byte[] content){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));}
        catch(GeneralSecurityException impossible){throw new AssertionError(impossible);}
    }

    /** Every entry and list of the frozen library. Anything that cannot be read is an error, never a shorter manifest. */
    private synchronized byte[] manifest()throws IOException{
        File base=library();
        var entries=new JSONArray();
        var lists=new JSONArray();
        try{
            if(!Files.notExists(base.toPath())&&!listCatalog(base,entries,lists))listFolders(base,entries);
            return new JSONObject().put("entries",entries).put("lists",lists).toString().getBytes(StandardCharsets.UTF_8);
        }catch(JSONException|RuntimeException unreadable){throw new IOException("NOTEBOOK_MANIFEST_UNAVAILABLE",unreadable);}
    }
    private static JSONObject entry(String id,String sha256)throws IOException,JSONException{
        if(!id.matches(ENTRY_ID))throw new IOException("NOTEBOOK_INVALID_FILE");
        return new JSONObject().put("id",id).put("sha256",sha256);
    }
    /**
     * Opening a database replays its journal, so that happens to a copy and the original stays as the old app left it.
     * @return false when the old app had not written a catalog yet
     */
    private boolean listCatalog(File base,JSONArray entries,JSONArray lists)throws IOException,JSONException{
        File copy=scratch();
        discard(copy);
        Files.createDirectories(copy.toPath());
        try{
            for(String name:CATALOG){
                File file=new File(base,name);
                if(!Files.notExists(file.toPath()))Files.copy(file.toPath(),new File(copy,name).toPath());
            }
            File catalog=new File(copy,CATALOG[0]);
            if(!catalog.exists())return false;
            try(var database=SQLiteDatabase.openDatabase(catalog,new SQLiteDatabase.OpenParams.Builder()
                    .setErrorHandler(damaged->android.util.Log.e("NotebookTransfer","Old catalog is damaged")).build())){
                int version=database.getVersion();
                if(version<0||version>LAST_PLAIN_VERSION)throw new IOException("NOTEBOOK_VERSION_UNSUPPORTED");
                if(version==0)return false;
                try(var rows=database.rawQuery("SELECT id,sha256 FROM entries ORDER BY id",null)){
                    while(rows.moveToNext())entries.put(entry(rows.getString(0),rows.getString(1)));
                }
                try(var rows=database.rawQuery("SELECT id FROM lists ORDER BY id",null)){
                    while(rows.moveToNext())lists.put(rows.getString(0));
                }
                return true;
            }
        }finally{discard(copy);}
    }
    /** Before there was a catalog, each entry described itself in its folder. */
    private static void listFolders(File base,JSONArray entries)throws IOException,JSONException{
        String[] folders=base.list((directory,name)->name.matches(ENTRY_ID));
        if(folders==null)throw new IOException("NOTEBOOK_MANIFEST_UNAVAILABLE");
        Arrays.sort(folders);
        for(String id:folders){
            var saved=new JSONObject(new String(Files.readAllBytes(new File(base,id+"/entry.json").toPath()),StandardCharsets.UTF_8));
            if(!id.equals(saved.getString("id")))throw new IOException("NOTEBOOK_INVALID_FILE");
            entries.put(entry(id,saved.getString("sha256")));
        }
    }

    /** All of it or an error. A pipe that ends early looks the same to its reader as one that is complete. */
    private synchronized ParcelFileDescriptor complete(byte[] content)throws IOException{
        File file=File.createTempFile("transfer",null,getContext().getNoBackupFilesDir());
        try{
            Files.write(file.toPath(),content);
            return ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
        }finally{discard(file);}   // The open descriptor keeps it readable.
    }
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        // Open until the second receipt: a copy lost after the first one is made again from here.
        if(state().getBoolean("sealed",false)||!"r".equals(mode))
            throw new FileNotFoundException("No pending Notebook transfer");
        File base = library();
        if ("/manifest".equals(uri.getPath())) {
            try { return complete(manifest()); }
            catch (IOException unreadable) { throw new FileNotFoundException("NOTEBOOK_MANIFEST_UNAVAILABLE"); }
        }
        // The package update has stopped all catalog writers. A seekable descriptor lets
        // the receiver resume an interrupted file without streaming preceding originals.
        if (!"/inventory".equals(uri.getPath())) {
            String name = uri.getLastPathSegment();
            if (name == null || !name.matches("catalog[.]db(-journal|-wal)?|[0-9a-f]{64}/(original|entry[.]json)"))
                throw new FileNotFoundException("Unknown Notebook file");
            return ParcelFileDescriptor.open(new File(base, name), ParcelFileDescriptor.MODE_READ_ONLY);
        }
        try { return complete(inventory()); }
        catch (IOException unreadable) { throw new FileNotFoundException("NOTEBOOK_TRANSFER_UNAVAILABLE"); }
    }
    private byte[] inventory()throws IOException{
        File base=library();
        var content=new ByteArrayOutputStream();
        var out=new DataOutputStream(content);
        if(base.exists()){
            for(String name:CATALOG)describe(base,name,out);
            try(var folders=Files.newDirectoryStream(base.toPath())){
                for(var folder:folders){
                    String id=folder.getFileName().toString();
                    if(!id.matches(ENTRY_ID))continue;
                    describe(base,id+"/original",out);
                    describe(base,id+"/entry.json",out);
                }
            }
        }
        out.writeUTF("");
        return content.toByteArray();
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
