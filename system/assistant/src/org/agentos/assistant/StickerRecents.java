package org.agentos.assistant;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.*;
import org.json.JSONObject;
import static org.agentos.assistant.StickerMatch.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Single-use app_process entry point. Never generates, posts, persists or logs the screen. */
public final class StickerRecents {
    private static final String MEDIA="content://org.agentos.assistant.stickers";
    private static final Path WORK=Path.of("/data/local/agentos/work");
    private static final Pattern ROW=Pattern.compile("Row: [0-9]+ handle=([0-9a-f-]{36}), modified_ms=[0-9]{13}, "
            +"source_bytes=[0-9]+, source_sha256=([0-9a-f]{64}), extension=[a-z]+");

    static byte[] command(int max,String... args) throws Exception {
        List<String> call=new ArrayList<>(List.of("/system/bin/timeout","40","/system/bin/content"));
        Collections.addAll(call,args);
        Process process=new ProcessBuilder(call).redirectErrorStream(true).start();
        try(InputStream stream=process.getInputStream()) {
            byte[] reply=stream.readNBytes(max+1);
            require(reply.length<=max && process.waitFor(2,TimeUnit.SECONDS),"RESPONSE_LIMIT");
            if(!args[0].equals("call") && (reply.length<8 || (reply[0]&255)!=137)) {
                String error=new String(reply,0,Math.min(reply.length,1024),UTF_8);
                require(!error.contains("STICKER_BAD_FILTERS") && !error.contains("EXACT_FILTERS_REQUIRED")
                        && !error.contains("STICKER_HELPER_UPDATE_REQUIRED"),"RECENT_API_UNAVAILABLE");
                require(!error.contains("STICKER_GRANT_REQUIRED"),"USER_FOLDER_GRANT_REQUIRED");
                require(!error.contains("STICKER_HELPER_"),"STICKER_HELPER_UNAVAILABLE");
                require(!error.contains("NARROW_TIME_RANGE"),"MEDIA_BUDGET_EXCEEDED");
            }
            require(process.exitValue()==0,"CONTENT_COMMAND_FAILED");
            return reply;
        } finally { if(process.isAlive()) process.destroyForcibly(); }
    }

    @FunctionalInterface
    interface MediaQuery { String list(String filter) throws Exception; }

    static Map<String,String> files(MediaQuery query) throws Exception {
        String response;
        try {
            // Detect media support independently of the workspaces/frame backport.
            // The media query never accepts an image folder.
            response=query.list("recent=32");
        } catch(IllegalArgumentException e) {
            // Older providers enforce a stricter one-hour window. Never fallback on denied access.
            if(!"RECENT_API_UNAVAILABLE".equals(e.getMessage())) throw e;
            response=query.list("latest=32");
        }
        Map<String,String> handles=new LinkedHashMap<>();
        for(String row:response.trim().split("\n")) {
            require(!row.startsWith("No result"),"NO_STICKER_ORIGINALS");
            Matcher m=ROW.matcher(row.trim());
            require(m.matches(),"STICKER_PROVIDER_UNAVAILABLE");
            handles.putIfAbsent(m.group(2),m.group(1));
        }
        require(!handles.isEmpty() && handles.size()<=32,"INVALID_MEDIA_COUNT");
        return handles;
    }

    private static Map<String,String> files() throws Exception {
        return files(filter->new String(command(65536,"query","--user","0","--uri",
                MEDIA+"/media?kind=stickers&"+filter),UTF_8));
    }

    private record Candidate(String source,String digest,byte[] png) {}
    private static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static List<Integer> identify(StickerScreen screen,List<Sample> samples) throws Exception {
        JSONObject ui=screen.inspect();
        List<Evidence> evidence=new ArrayList<>();
        List<Box> cells=null;
        for(int phase=0;phase<5;phase++) {
            if(phase>0) {
                Thread.sleep(193L+phase*29L);
                ui=screen.inspect();
            }
            Pixels pixels=screen.frame();
            try {
                List<Box> boxes=StickerScreen.structure(ui,pixels);
                if(cells==null) {
                    cells=boxes;
                    for(int i=0;i<cells.size();i++) evidence.add(new Evidence(samples.size()));
                }
                require(boxes.size()==cells.size(),"GRID_CHANGED");
                Set<Integer> choices=new LinkedHashSet<>();
                IllegalArgumentException unresolved=null;
                for(int i=0;i<boxes.size() && choices.size()<8;i++) {
                    Box box=boxes.get(i),first=cells.get(i);
                    require(Math.abs(box.cx()-first.cx())<=3 && Math.abs(box.cy()-first.cy())<=3,"GRID_CHANGED");
                    Evidence item=evidence.get(i);
                    item.add(pixels,box,samples);
                    try {choices.add(item.winner(i+1));}
                    catch(IllegalArgumentException error) {unresolved=error; break;}
                }
                if(unresolved==null) {
                    List<Box> confirmed=StickerScreen.structure(screen.inspect(),pixels);
                    require(confirmed.size()==boxes.size(),"GRID_CHANGED");
                    for(int k=0;k<boxes.size();k++) {
                        Box a=boxes.get(k), b=confirmed.get(k);
                        require(a.l==b.l && a.r==b.r && a.t==b.t && a.b==b.b,"GRID_CHANGED");
                    }
                    return new ArrayList<>(choices);
                }
                if(phase==4) throw unresolved;
            } finally {Arrays.fill(pixels.pixels,0);}
        }
        throw new IllegalArgumentException("NO_CONFIDENT_MATCH");
    }

    private static void save(List<Candidate> candidates,List<Integer> selection) throws Exception {
        require(!selection.isEmpty() && selection.size()<=8,"INVALID_COUNT");
        require(WORK.equals(WORK.toRealPath()),"WORKSPACE_REQUIRED");
        Path dir=WORK.resolve("wa."+UUID.randomUUID().toString().substring(0,8));
        Files.createDirectory(dir);
        List<Path> created=new ArrayList<>();
        try {
            StringBuilder manifest=new StringBuilder();
            int index=0;
            for(int number:selection) {
                Candidate c=candidates.get(number);
                Path path=dir.resolve((++index)+".png");
                Files.createFile(path);
                created.add(path);
                Files.write(path,c.png,LinkOption.NOFOLLOW_LINKS);
                require(sha(Files.readAllBytes(path)).equals(c.digest),"IMAGE_CHANGED");
                manifest.append(index).append('\t').append(c.source).append('\t').append(c.digest).append('\n');
            }
            Path indexFile=dir.resolve("selection.tsv");
            Files.createFile(indexFile);
            created.add(indexFile);
            Files.write(indexFile,manifest.toString().getBytes(UTF_8),LinkOption.NOFOLLOW_LINKS);
        } catch(Exception error) {
            for(Path path:created) Files.deleteIfExists(path);
            Files.deleteIfExists(dir);
            throw error;
        }
        System.out.println(dir);
    }

    private static void run() throws Exception {
        StickerScreen screen=new StickerScreen();
        JSONObject initial=screen.inspect();
        Pixels frame=screen.frame();
        try {
            StickerScreen.structure(initial,frame);
            screen.inspect(); // Recheck the allocation and WhatsApp window before opening any media.
        }
        finally {Arrays.fill(frame.pixels,0);}
        Map<String,String> sources=files();
        List<Candidate> candidates=new ArrayList<>();
        List<Sample> samples=new ArrayList<>();
        Set<String> hashes=new HashSet<>();
        for(Map.Entry<String,String> entry:sources.entrySet()) {
            byte[] png=command(2097152,"read","--user","0","--uri",MEDIA+"/png/"+entry.getValue());
            String hash=sha(png);
            if(!hashes.add(hash)) continue;
            Pixels decoded=StickerScreen.decode(png,true);
            Sample sample;
            try {sample=new Sample(decoded,samples.size());}
            catch(IllegalArgumentException ignored) {continue;} // sparse, not a visual match
            samples.add(sample);
            candidates.add(new Candidate(entry.getKey(),hash,png));
        }
        require(!samples.isEmpty(),"NO_STICKER_ORIGINALS");
        List<Integer> selected=identify(screen,samples);
        require(sources.keySet().equals(files().keySet()),"SOURCES_CHANGED");
        save(candidates,selected);
    }

    public static void main(String[] args) {
        try {
            require(args.length==0,"NO_ARGUMENTS");
            run();
        } catch(Exception | LinkageError | OutOfMemoryError e) {
            String code=e instanceof IllegalArgumentException ? e.getMessage() : null;
            System.err.println(code!=null && code.matches("[A-Z_0-9]{2,64}") ? code : "RECOGNITION_UNAVAILABLE");
            System.exit(1);
        }
    }
}
