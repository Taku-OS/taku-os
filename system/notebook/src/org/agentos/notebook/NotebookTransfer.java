package org.agentos.notebook;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;

/** Called once under the catalog lock, before the first open. A fresh image has no transfer provider. */
final class NotebookTransfer {
    private static final Uri SOURCE=Uri.parse("content://org.agentos.notebook.transfer");

    static void prepare(Context context, File target)throws IOException {
        if (!"org.agentos.memory".equals(context.getPackageName())) return;
        var pm=context.getPackageManager();
        var source=pm.resolveContentProvider(SOURCE.getAuthority(),0);
        if(source==null)return;
        if(!"org.agentos.notebook".equals(source.packageName) ||
                pm.checkSignatures(source.packageName,context.getPackageName())!=PackageManager.SIGNATURE_MATCH)
            throw new IOException("UNTRUSTED_NOTEBOOK_TRANSFER");
        var resolver=context.getContentResolver();
        var status=resolver.call(SOURCE,"status",null,null);
        if(status==null)throw new IOException("NOTEBOOK_TRANSFER_UNAVAILABLE");
        if(status.getBoolean("done"))return;

        File pending=new File(target,".receipt-pending");
        if(!pending.exists()){
            if(target.exists())throw new IOException("NOTEBOOK_TARGET_ALREADY_EXISTS");
            File staging=new File(target.getParentFile(),"notebook-transfer");
            if(staging.exists()){
                try(var tree=Files.walk(staging.toPath())){
                    for(var path:tree.sorted(Comparator.reverseOrder()).toList())Files.delete(path);
                }
            }
            Files.createDirectory(staging.toPath());
            try(var stream=resolver.openInputStream(SOURCE.buildUpon().appendPath("catalog").build())){
                if(stream==null)throw new IOException("NOTEBOOK_TRANSFER_UNAVAILABLE");
                var input=new DataInputStream(new BufferedInputStream(stream));
                byte[] buffer=new byte[65536];
                for(String name;(name=input.readUTF()).length()>0;){
                    if(!name.matches("catalog[.]db(-journal|-wal)?|[0-9a-f]{64}/(original|entry[.]json)"))
                        throw new IOException("INVALID_NOTEBOOK_FILE");
                    File file=new File(staging,name);
                    Files.createDirectories(file.getParentFile().toPath());
                    long remaining=input.readLong();
                    if(remaining<0)throw new IOException("INVALID_NOTEBOOK_LENGTH");
                    try(var output=new FileOutputStream(file)){
                        while(remaining>0){
                            int n=(int)Math.min(remaining,buffer.length);
                            input.readFully(buffer,0,n);
                            output.write(buffer,0,n);
                            remaining-=n;
                        }
                    }
                }
            }
            Files.createFile(new File(staging,pending.getName()).toPath());
            Files.move(staging.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE);
        }
    }

    // Acknowledge only after SQLite opened the copied catalog and replayed any journal.
    static void finish(Context context,File target)throws IOException {
        File pending=new File(target,".receipt-pending");
        if(!pending.exists())return;
        var receipt=context.getContentResolver().call(SOURCE,"complete",null,null);
        if(receipt==null || !receipt.getBoolean("done"))throw new IOException("NOTEBOOK_TRANSFER_PENDING");
        Files.delete(pending.toPath());
    }
}
