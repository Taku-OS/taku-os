package ai.taku.lab.stickermedia;

import java.io.*;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

/** No caller supplied files, SQL, URI roots or output paths. Millisecond interval [from, before). */
final class MediaScope {
    static final int MAX_ITEMS=32, MAX_FILE=8*1024*1024, MAX_SUM=24*1024*1024;
    private static final String BASE="primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp ";
    private static final Pattern NUM=Pattern.compile("[1-9][0-9]{12}");
    final String kind;
    final int latest;
    final boolean recent;
    final long from, before;
    static String root(String kind) {
        if ("stickers".equals(kind)) return BASE+"Stickers";
        if ("images".equals(kind)) return BASE+"Images";
        throw new IllegalArgumentException("INVALID_KIND");
    }
    MediaScope(Map<String,String> p) {
        kind=p.get("kind");
        root(kind);
        recent="stickers".equals(kind) && p.keySet().equals(Set.of("kind","recent"));
        if(recent || p.keySet().equals(Set.of("kind","latest"))){
            String n=p.get(recent ? "recent" : "latest");
            if(n==null || !n.matches("[1-9][0-9]?") || Integer.parseInt(n)>MAX_ITEMS)
                throw new IllegalArgumentException("BAD_LATEST_COUNT");
            latest=Integer.parseInt(n);
            from=1000000000000L;
            before=10000000000000L;
            return;
        }
        if (!p.keySet().equals(Set.of("kind","from","before"))) throw new IllegalArgumentException("EXACT_FILTERS_REQUIRED");
        latest=0;
        from=parse(p.get("from"));
        before=parse(p.get("before"));
        if (before<=from || before-from>3600000L) throw new IllegalArgumentException("ONE_HOUR_MAX");
    }
    private static long parse(String v) {
        if (v==null || !NUM.matcher(v).matches()) throw new IllegalArgumentException("MILLISECONDS_REQUIRED");
        return Long.parseLong(v);
    }
    boolean accepts(String id,long time,long size) {
        if (id==null || time<from || time>=before || size<=0 || size>MAX_FILE) return false;
        String prefix=root(kind)+"/";
        if(!id.startsWith(prefix))return false;
        String name=id.substring(prefix.length());
        if(name.startsWith("Sent/"))name=name.substring(5);
        if(name.startsWith(".") || name.length()>230 || name.indexOf('/')>=0 ||
                name.indexOf('\\')>=0 || name.indexOf('%')>=0 || name.chars().anyMatch(Character::isISOControl))return false;
        int dot=name.lastIndexOf('.');
        return dot>0 && Set.of("jpg","jpeg","png","webp","gif","was").contains(name.substring(dot+1).toLowerCase(Locale.ROOT));
    }
    static byte[] read(InputStream input,long len,MediaJobs.Deadline deadline) throws IOException {
        if (input==null || len<14 || len>MAX_FILE) throw new IOException("BAD_SIZE");
        try {
            deadline.watch(input);
            byte[] bytes=new byte[(int)len];
            for (int at=0;at<bytes.length;) {
                deadline.check();
                int n=input.read(bytes,at,Math.min(32768,bytes.length-at));
                if(n<=0)throw new IOException("CHANGED_SIZE");
                at+=n;
            }
            deadline.check();
            if(input.read()!=-1)throw new IOException("CHANGED_SIZE");
            deadline.check();
            return bytes;
        } finally { deadline.unwatch(); }
    }
    static String sha(byte[] data) {
        try {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException e){ throw new AssertionError(e); }
    }
    static void budget(long total,int items) {
        if(total>MAX_SUM || items>MAX_ITEMS)throw new IllegalArgumentException("NARROW_TIME_RANGE");
    }
}
