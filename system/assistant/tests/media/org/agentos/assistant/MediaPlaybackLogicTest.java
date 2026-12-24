package org.agentos.assistant;

import java.util.List;
import java.util.Locale;

public final class MediaPlaybackLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void fails(String code, Runnable work) {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static MediaPlaybackLogic.Track track(long id, String title, String artist, String album, long albumId,
                                                  long artistId, long modified, boolean music) {
        return new MediaPlaybackLogic.Track(id, title, artist, album, albumId, artistId, id * 1000, (int) id, 2026,
                "audio/flac", "File-" + id + ".flac", "Music/", 100, modified, music);
    }
    private static MediaPlaybackLogic.Page<MediaPlaybackLogic.Track> tracks(List<MediaPlaybackLogic.Track> rows,
                                                                         String query, String sort, int limit, int offset) {
        return MediaPlaybackLogic.tracks(rows, query, "", "", null, null, true, sort, limit, offset);
    }
    private static MediaPlaybackLogic.Session session(String name, int state) {
        return new MediaPlaybackLogic.Session(name, name, state, MediaPlaybackLogic.stateName(state), 200, 1, 100,
                null, null, null, 1000, null);
    }
    public static void main(String[] ignored) {
        List<MediaPlaybackLogic.Track> rows = List.of(track(1,"alpha","Iris","One",10,100,10,true),
                track(2,"Beta","Iris","One",10,100,20,true), track(3,"gamma","Zed","Two",20,200,20,true),
                track(4,"BELL","System","Alerts",30,300,99,false), track(5,"delta","Iris","Three",40,100,5,true));
        var recent = tracks(rows, "", "recent", 2, 0);
        check(recent.total()==4 && recent.nextOffset()==2 && recent.items().get(0).id()==3 && recent.items().get(1).id()==2,"Recent tie-break and music filter");
        var tail = tracks(rows,"","recent",2,recent.nextOffset());
        check(tail.items().get(0).id()==1 && tail.items().get(1).id()==5 && tail.nextOffset()==null,"Last page");
        check(tracks(rows,"","recent",50,Integer.MAX_VALUE).items().isEmpty(),"Overflow-safe empty page");
        check(tracks(rows,"","title",50,0).items().stream().map(MediaPlaybackLogic.Track::id).toList().equals(List.of(1L,2L,5L,3L)),"Title case-insensitive order");
        check(tracks(rows,"","artist",50,0).items().get(3).artist().equals("Zed"),"Artist order");
        check(tracks(rows,"ALP","recent",20,0).total()==1 && tracks(rows,"oNe","recent",20,0).total()==2
                && tracks(rows,"FILE-3","recent",20,0).total()==1,"Query searches title, album and displayName");
        Locale previous=Locale.getDefault();
        try { Locale.setDefault(Locale.forLanguageTag("tr-TR")); check(tracks(rows,"IRIS","recent",20,0).total()==3,"Query uses ROOT locale"); }
        finally { Locale.setDefault(previous); }
        check(MediaPlaybackLogic.tracks(rows,"","ir","on",10L,100L,true,"recent",20,0).total()==2,"Combined text and ID filters");
        check(MediaPlaybackLogic.tracks(rows,"","","",20L,100L,true,"recent",20,0).total()==0,"All filters intersect");
        check(MediaPlaybackLogic.tracks(rows,"","","",null,null,false,"recent",20,0).items().get(0).id()==4,"musicOnly false includes nonmusic");
        var albums=MediaPlaybackLogic.albums(rows,"","",true,20,0);
        check(albums.total()==3 && albums.items().get(0).albumId()==10 && albums.items().get(0).trackCount()==2
                && albums.items().get(0).totalDurationMs()==3000,"Album grouping, count, duration and order");
        check(MediaPlaybackLogic.albums(rows,"Beta","ir",true,20,0).items().get(0).trackCount()==1,"Albums aggregate filtered tracks");
        check(MediaPlaybackLogic.albums(rows,"","",false,1,0).nextOffset()==1,"Albums pagination and nonmusic");
        var artists=MediaPlaybackLogic.artists(rows,"",true,20,0);
        check(artists.total()==2 && artists.items().get(0).albumCount()==2 && artists.items().get(0).trackCount()==3,"Distinct albums per artist");
        check(MediaPlaybackLogic.artists(rows,"Two",true,20,0).items().get(0).artistId()==200,"Artists filter on source tracks");
        check(MediaPlaybackLogic.artists(rows,"",false,1,1).nextOffset()==2,"Artists pagination");
        var ties=List.of(track(8,"same","Same","Same",8,8,1,true),track(7,"same","Same","Same",7,7,1,true));
        check(MediaPlaybackLogic.albums(ties,"","",true,20,0).items().get(0).albumId()==7,"Album ID tie-break");
        check(MediaPlaybackLogic.artists(ties,"",true,20,0).items().get(0).artistId()==7,"Artist ID tie-break");
        var empty=tracks(List.of(),"","recent",20,0);
        check(empty.total()==0 && empty.nextOffset()==null,"Empty library");
        for(int limit:new int[]{0,51}) fails("INVALID_LIMIT",()->tracks(rows,"","recent",limit,0));
        fails("INVALID_OFFSET",()->tracks(rows,"","recent",20,-1));
        fails("INVALID_SORT",()->tracks(rows,"","year",20,0));
        fails("INVALID_LIMIT",()->MediaPlaybackLogic.albums(rows,"","",true,51,0));
        fails("INVALID_OFFSET",()->MediaPlaybackLogic.artists(rows,"",true,20,-1));
        var stopped=session("stopped",1); var paused=session("paused",2); var buffering=session("buffering",6); var playing=session("playing",3);
        check(MediaPlaybackLogic.pickSession(List.of(stopped,paused,playing),"")==playing,"Playing wins");
        check(MediaPlaybackLogic.pickSession(List.of(stopped,buffering),null)==buffering,"Buffering beats stopped");
        check(MediaPlaybackLogic.pickSession(List.of(stopped,paused),"")==paused,"Paused beats stopped");
        check(MediaPlaybackLogic.pickSession(List.of(stopped,playing),"stopped")==stopped,"Exact package wins");
        check(MediaPlaybackLogic.pickSession(List.of(playing),"PLAYING")==null,"Package match exact");
        check(MediaPlaybackLogic.pickSession(List.of(stopped),"")==stopped && MediaPlaybackLogic.pickSession(List.of(),"")==null,"Fallback/empty selection");
        String[] names={"none","stopped","paused","playing","fast_forwarding","rewinding","buffering","error","connecting","skipping_to_previous","skipping_to_next","skipping_to_queue_item"};
        for(int i=0;i<names.length;i++)check(names[i].equals(MediaPlaybackLogic.stateName(i)),"State " + i);
        check(MediaPlaybackLogic.stateName(-1).equals("unknown") && MediaPlaybackLogic.stateName(12).equals("unknown"),"Unknown states");
        check(playing.title().isEmpty() && playing.supportedActions().isEmpty(),"Absent metadata safe");
        System.out.println("MediaPlaybackLogicTest: " + checks + " checks passed");
    }
}
