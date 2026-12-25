package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import java.io.File;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Exercise production MediaStore requests against a generated, lazily read library. */
public final class MediaPlaybackStoreTest {
    private static int checks;
    private static synchronized void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static final class Resolver extends ContentResolver {
        int tracksRead, countReads, groupRows;
        volatile CountDownLatch entered, resume;
        int size = 200_000;
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
            check(!Thread.currentThread().getName().equals("main"), "No MediaStore work on caller");
            check(signal != null && !signal.isCanceled(), "Cancellable read");
            String selection=args.getString(QUERY_ARG_SQL_SELECTION);
            String[] values=args.getStringArray(QUERY_ARG_SQL_SELECTION_ARGS);
            check(selection.contains("is_pending=0") && selection.contains("is_trashed=0"), "No pending or trashed files");
            boolean count=columns.length==1, track=columns.length>4, artist=columns.length==3;
            int limit=args.getInt(QUERY_ARG_LIMIT), offset=args.getInt(QUERY_ARG_OFFSET);
            String order=args.getString(QUERY_ARG_SQL_SORT_ORDER);
            if (count || track) {
                check(selection.contains("is_music=?") && selection.contains("album_id=?") && selection.contains("artist_id=?"),
                        "Selection filters before paging");
                check(!selection.contains("x%") && selection.contains("LIKE ? ESCAPE '!'")
                        && Arrays.equals(values,new String[]{"1","123","456","%x!%!_!!%","%x!%!_!!%","%x!%!_!!%","%x!%!_!!%","%Anne%","%First%"}),
                        "Bound literal filters and escaped wildcards");
                if (count) {
                    check(columns[0].equals("_id") && order==null, "Count query only needs ID");
                    countReads++;
                } else {
                    check(limit==2 && offset==17 && order.equals("date_modified DESC, _id DESC"),"Provider handles limit, offset and order");
                }
            } else {
                check(!selection.contains("is_music") && limit==100_001 && offset==0, "Bound aggregation scan");
                check(order.startsWith(artist?"artist COLLATE NOCASE ASC":"album COLLATE NOCASE ASC"), "Stream sorted groups");
            }
            if (entered != null) {
                entered.countDown();
                try { resume.await(3, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            }
            int[] pos={offset-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(),new Class<?>[]{Cursor.class},(proxy,method,params)->switch(method.getName()) {
                case "moveToNext" -> {
                    if (count) throw new AssertionError("Cannot iterate the count projection");
                    boolean present=++pos[0]<size && pos[0]-offset<limit;
                    if (present) { if (track) tracksRead++; else groupRows++; }
                    yield present;
                }
                case "getColumnIndex" -> Arrays.asList(columns).indexOf(params[0]);
                case "isNull" -> false;
                case "getCount" -> size;
                case "getLong" -> switch (columns[(int)params[0]]) {
                    case "_id" -> (long)size-pos[0];
                    case "album_id" -> pos[0]/2L;
                    case "artist_id" -> pos[0]/6L;
                    case "is_music" -> 1L;
                    case "duration" -> 1500L;
                    default -> 0L;
                };
                case "getString" -> columns[(int)params[0]]+"-"+pos[0];
                case "close" -> null;
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public int update(Uri uri, ContentValues v, String s, String[] args) { throw new AssertionError(); }
        @Override public int update(Uri uri, ContentValues v, Bundle b) { throw new AssertionError(); }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new AssertionError(); }
        @Override public int delete(Uri uri, String s, String[] args) { throw new AssertionError(); }
        @Override public OutputStream openOutputStream(Uri uri) { throw new AssertionError(); }
    }
    private static JSONObject tracks(Context context) throws Exception {
        return MediaPlaybackStore.call(context,"tracks",new JSONObject().put("limit",2).put("offset",17)
                .put("albumId",123).put("artistId",456).put("query","x%_!").put("artist","Anne").put("album","First"),2000);
    }
    private static CompletableFuture<JSONObject> delayed(Context context) {
        return CompletableFuture.supplyAsync(()->{
            try { return tracks(context); }
            catch (Exception error) { throw new AssertionError(error); }
        });
    }
    public static void main(String[] args) throws Exception {
        Resolver resolver=new Resolver();
        Context context=new Context(resolver,new File("."));
        JSONObject tracks=tracks(context);
        check(tracks.getInt("total")==200_000 && tracks.getInt("nextOffset")==19 && tracks.getJSONArray("items").length()==2
                && tracks.getJSONArray("items").getJSONObject(0).getLong("id")==199_983L,"Large library page");
        check(resolver.countReads==1 && resolver.tracksRead==2,"Only two full rows fetched");
        resolver.size=60_000;
        JSONObject argsPage=new JSONObject().put("limit",1).put("offset",2).put("musicOnly",false);
        JSONObject albums=MediaPlaybackStore.call(context,"albums",argsPage,2000);
        JSONObject album=albums.getJSONArray("items").getJSONObject(0);
        check(albums.getInt("total")==30_000 && albums.getInt("nextOffset")==3 && album.getLong("albumId")==2
                && album.getInt("trackCount")==2 && album.getLong("totalDurationMs")==3000,"Aggregate only current album");
        JSONObject artists=MediaPlaybackStore.call(context,"artists",argsPage,2000);
        JSONObject artist=artists.getJSONArray("items").getJSONObject(0);
        check(artists.getInt("total")==10_000 && artist.getInt("trackCount")==6 && artist.getInt("albumCount")==3,
                "Artist counts distinct albums and tracks");
        check(resolver.tracksRead==2 && resolver.groupRows==120_000,"No full tracks for group reads");
        resolver.size=101_000;
        try { MediaPlaybackStore.call(context,"artists",argsPage,2000); throw new AssertionError("Unbounded scan"); }
        catch (IllegalArgumentException expected) { check("RESULT_TOO_LARGE_NARROW_QUERY".equals(expected.getMessage()),"Bound aggregation"); }
        resolver.entered=new CountDownLatch(2); resolver.resume=new CountDownLatch(1);
        var first=delayed(context); var second=delayed(context);
        check(resolver.entered.await(1,TimeUnit.SECONDS),"Two outstanding reads");
        try { tracks(context); throw new AssertionError("Unbounded reads"); }
        catch (IllegalStateException expected) { check("MEDIA_LIBRARY_BUSY".equals(expected.getMessage()),"Per-UID limit"); }
        finally { resolver.resume.countDown(); }
        first.get(2,TimeUnit.SECONDS);second.get(2,TimeUnit.SECONDS);
        check(tracks(context).getJSONArray("items").length()==2,"Completed readers release quota");
        System.out.println("MediaPlaybackStoreTest: " + checks + " checks passed");
    }
}
