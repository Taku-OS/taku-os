package org.agentos.assistant;

import java.util.List;
import java.util.Locale;

public final class RecorderLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static RecorderLogic.Recording row(long id, String title, String name, String path, long modified, boolean trash) {
        return new RecorderLogic.Recording(id, title, name, path, "audio/mp4", 1000, 500, 100, modified, trash);
    }
    public static void main(String[] ignored) {
        for (String path : new String[]{"Recordings/", "Recordings", "recordings/Sound records/", "RECORDINGS//Voice/", " Recordings\\Voice/ ", "./Recordings/"})
            check(RecorderLogic.isRecordingPath(path), "Recording path " + path);
        for (String path : new String[]{null, "", "Music/", "Ringtones/", "Alarms/", "Notifications/", "Recordings-old/",
                "Music/Recordings/", "Recordings/../Music/", "../Recordings/", "Recordings/../../Alarms/"})
            check(!RecorderLogic.isRecordingPath(path), "Out-of-scope path " + path);
        check(RecorderLogic.sanitizeTitle("  voice\n memo/\\../ \u202e\0today  ").equals("voice memo today"), "Filename sanitization");
        check(RecorderLogic.sanitizeTitle("会\u3000议\t笔记").equals("会 议 笔记"), "Unicode whitespace");
        for (String raw : new String[]{null, "", " \n/\\..", "."}) check(RecorderLogic.sanitizeTitle(raw).matches("Recording_[0-9]+"), "Fallback title");
        check(RecorderLogic.sanitizeTitle("x".repeat(101)).length() == 100, "Length bound");
        check(RecorderLogic.sanitizeTitle("x".repeat(99) + "😀").length() == 99, "No split surrogate");
        List<RecorderLogic.Recording> rows = List.of(row(1,"First","one.m4a","Recordings/",100,false),
                row(2,"SECOND","two.m4a","Recordings/Sound records/",200,false),
                row(3,"Third","THREE.m4a","Recordings/",200,false), row(4,"Trash","four.m4a","Recordings/",300,true),
                row(5,"Music","five.mp3","Music/",999,false), row(6,null,null,null,1000,false));
        var page = RecorderLogic.filterAndPage(rows,null,false,2,0);
        check(page.total()==3 && page.items().get(0).id()==3 && page.items().get(1).id()==2 && page.nextOffset()==2,"Scope, newest order and tie break");
        page = RecorderLogic.filterAndPage(rows,"",false,2,2);
        check(page.items().get(0).id()==1 && page.nextOffset()==null,"Last page");
        check(RecorderLogic.filterAndPage(rows,"",true,50,0).total()==4,"Include trash only within recordings");
        check(RecorderLogic.filterAndPage(rows,"",true,20,Integer.MAX_VALUE).items().isEmpty(),"Offset cannot overflow");
        for (String query : new String[]{"second", "TWO.M4A", "sound RECORDS"})
            check(RecorderLogic.filterAndPage(rows,query,false,20,0).items().get(0).id()==2,"Search " + query);
        Locale original = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            check(RecorderLogic.filterAndPage(rows,"FIRST",false,20,0).total()==1,"Locale-independent search");
        } finally { Locale.setDefault(original); }
        for (int limit : new int[]{0,51,-1}) {
            try { RecorderLogic.filterAndPage(rows,"",false,limit,0); throw new AssertionError("Accepted limit"); }
            catch (IllegalArgumentException expected) { check(expected.getMessage().equals("INVALID_LIMIT"),"Bad limit"); }
        }
        try { RecorderLogic.filterAndPage(rows,"",false,20,-1); throw new AssertionError("Accepted offset"); }
        catch (IllegalArgumentException expected) { check(expected.getMessage().equals("INVALID_OFFSET"),"Bad offset"); }
        System.out.println("RecorderLogicTest: " + checks + " checks passed");
    }
}
