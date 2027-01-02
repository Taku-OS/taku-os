package org.agentos.memory;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import org.agentos.notebook.LibraryCipher;
import org.agentos.notebook.SealedTables;
import org.agentos.notebook.SealedTables.Table;

/**
 * Creates and upgrades memories.db. Version 3 and older held plain text; they are brought to the last plain layout where
 * they are, then replaced by an encrypted copy (see {@link SealedTables}). A new install takes the same path when empty.
 */
final class MemorySchema {
 static final String FILE="memories.db";
 static final int VERSION=4;
 private static final int PLAIN=3;

 static SealedTables sealed(LibraryCipher cipher){
  List<String> id=List.of("id");
  return new SealedTables("memories",cipher,
   new Table("memories",id,Set.of("title","body","head","fresh","lines","category"),Set.of(),true),
   new Table("revisions",List.of("id","revision"),Set.of("title","body")),
   new Table("line_store",List.of("k"),Set.of("x")),
   new Table("vectors",id,Set.of(),Set.of("v"),false),
   new Table("nodes",List.of("nid","ver"),Set.of("data"),Set.of("v"),false),
   new Table("gen_jobs",List.of("token"),Set.of("input","result")),
   new Table("boards",List.of("t"),Set.of("data")),
   new Table("profiles2",List.of("t"),Set.of("data")),
   new Table("kv",List.of("k"),Set.of("v")),
   new Table("nudges",id,Set.of("title","body","anchor","context","feedback")),
   new Table("explicit_memory",id,Set.of("body","category","image","source_ref","source_label")),
   new Table("explicit_vectors",id,Set.of(),Set.of("v"),false),
   new Table("routine",List.of("key"),Set.of("value")));
 }

 static void prepare(Context context,SealedTables sealed,LibraryCipher cipher,SharedPreferences prefs)throws IOException{
  File file=context.getDatabasePath(FILE);
  int version=SealedTables.version(file);
  // A new library only ever appears complete, so a file without a version is one that lost its content.
  if(version==0&&file.exists())throw new IOException("MEMORY_LIBRARY_DAMAGED");
  if(version<0||version>VERSION)throw new IOException("MEMORY_VERSION_UNSUPPORTED");
  if(version<VERSION)sealed.replace(file,VERSION,MemorySchema::plain,MemorySchema::current,
   library->{
    String name=prefs.getString("userName",null);
    if(name!=null)library.execSQL("INSERT OR REPLACE INTO kv(k,v) VALUES('userName',?)",new Object[]{name});
   },library->{},(table,column,value)->rewrite(cipher,table,column,value));
  // The name used to sit in the plain settings file, and older versions wrote whole error texts there.
  if(prefs.contains("userName")||prefs.contains("lastError"))prefs.edit().remove("userName").remove("lastError").commit();
 }

 /** Unkeyed fingerprints would still allow guessing a sentence, so each becomes a keyed one. */
 private static Object rewrite(LibraryCipher cipher,String table,String column,Object value){
  if(!(value instanceof String text))return value;
  return switch(table+"."+column){
   case "memories.digest","forgotten.digest","explicit_captures.utterance"->cipher.blind(text);
   case "explicit_memory.operation"->text.matches("[0-9a-f]{64}(:.*)?")?cipher.blind(text.substring(0,64))+text.substring(64):text;
   case "line_store.k","line_pairs.k","line_pairs.ck"->Delta.keyed(cipher.blind(text));
   case "memories.lines"->{
    if(text.isEmpty())yield text;
    StringJoiner keys=new StringJoiner(",");
    for(String key:text.split(","))keys.add(Delta.keyed(cipher.blind(key)));
    yield keys.toString();
   }
   default->value;
  };
 }

 static void plain(SQLiteDatabase db)throws IOException{
  int version=db.getVersion();
  if(version<0||version>PLAIN)throw new IOException("MEMORY_VERSION_UNSUPPORTED");
  db.beginTransaction();
  try{
   if(version==0)create(db);
   if(version==1){
    createQueue(db);
    long now=System.currentTimeMillis();
    db.execSQL("INSERT INTO analysis_queue(id,revision,queued_at,due_at) SELECT id,revision,?,? FROM memories WHERE analysis IN ('pending','error')",new Object[]{now,now+20000});
   }
   if(version==1||version==2)v3(db);
   additions(db);
   db.execSQL("DROP INDEX IF EXISTS memory_kw");
   db.execSQL("DROP INDEX IF EXISTS memory_kw2");
   db.setVersion(PLAIN);
   db.setTransactionSuccessful();
  }finally{db.endTransaction();}
 }

 private static void current(SQLiteDatabase db)throws IOException{
  plain(db);
  db.execSQL("ALTER TABLE memories ADD COLUMN deleted_at INTEGER");
  for(String column:new String[]{"category","image","source_ref","source_label"})
   db.execSQL("ALTER TABLE explicit_memory ADD COLUMN "+column+" TEXT NOT NULL DEFAULT ''");
  // note_id and note_revision name the source and the version the excerpt was taken from.
  db.execSQL("ALTER TABLE note_evidence ADD COLUMN source_kind TEXT NOT NULL DEFAULT 'knowledge'");
  db.execSQL("ALTER TABLE note_evidence ADD COLUMN source_state INTEGER NOT NULL DEFAULT "+ExplicitMemory.SOURCE_CURRENT);
  db.execSQL("ALTER TABLE note_evidence ADD COLUMN note_removals INTEGER NOT NULL DEFAULT 0");
  db.execSQL("CREATE TABLE person_grants(person_key TEXT PRIMARY KEY,allowed INTEGER NOT NULL)");
  db.execSQL("CREATE TABLE routine(key TEXT PRIMARY KEY,value TEXT NOT NULL,allowed INTEGER NOT NULL,learned INTEGER NOT NULL)");
 }

 private static void create(SQLiteDatabase db){
  db.execSQL("CREATE TABLE memories(id TEXT PRIMARY KEY,source TEXT NOT NULL,page TEXT NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,digest TEXT UNIQUE NOT NULL,first_seen INTEGER NOT NULL,last_seen INTEGER NOT NULL,revision INTEGER NOT NULL DEFAULT 1,category TEXT NOT NULL DEFAULT '未分类',analysis TEXT NOT NULL DEFAULT 'pending',model TEXT NOT NULL DEFAULT '',score REAL NOT NULL DEFAULT 0,decision TEXT NOT NULL DEFAULT 'none',confidence REAL NOT NULL DEFAULT 0,suggested_at INTEGER NOT NULL DEFAULT 0,task_id TEXT NOT NULL DEFAULT '',task_state TEXT NOT NULL DEFAULT '')");
  db.execSQL("CREATE TABLE revisions(id TEXT NOT NULL,revision INTEGER NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,at INTEGER NOT NULL,PRIMARY KEY(id,revision))");
  db.execSQL("CREATE TABLE forgotten(digest TEXT PRIMARY KEY,until_at INTEGER NOT NULL)");
  db.execSQL("CREATE INDEX memory_recent ON memories(last_seen DESC)");
  createQueue(db);v3(db);
 }
 /**
  * 0.18: who said a record. Empty for captured pages and notifications; "user" or "assistant" for a Taku conversation turn
  * (MemoryStore.chat). Idempotent.
  */
 static void speakers(SQLiteDatabase d){
  try(Cursor c=d.rawQuery("PRAGMA table_info(memories)",null)){while(c.moveToNext())if(c.getString(1).equals("speaker"))return;}
  d.execSQL("ALTER TABLE memories ADD COLUMN speaker TEXT NOT NULL DEFAULT ''");
 }
 /** Idempotent: safe to run again on a database that already has some of it. */
 static void v3(SQLiteDatabase d){
  Set<String> cols=new HashSet<>();try(Cursor c=d.rawQuery("PRAGMA table_info(memories)",null)){while(c.moveToNext())cols.add(c.getString(1));}
  boolean fresh=!cols.contains("head");
  for(String col:new String[]{"head","fresh","lines"})if(!cols.contains(col))d.execSQL("ALTER TABLE memories ADD COLUMN "+col+" TEXT NOT NULL DEFAULT ''");
  d.execSQL("CREATE TABLE IF NOT EXISTS line_store(k TEXT PRIMARY KEY,x TEXT NOT NULL)");
  d.execSQL("CREATE TABLE IF NOT EXISTS line_pairs(ck TEXT NOT NULL,k TEXT NOT NULL,PRIMARY KEY(ck,k))");
  d.execSQL("CREATE TABLE IF NOT EXISTS vectors(id TEXT PRIMARY KEY,v BLOB NOT NULL)");
  d.execSQL("CREATE TABLE IF NOT EXISTS nodes(nid TEXT NOT NULL,ver INTEGER NOT NULL,t INTEGER NOT NULL,data TEXT NOT NULL,v BLOB,PRIMARY KEY(nid,ver))");
  d.execSQL("CREATE TABLE IF NOT EXISTS gen_jobs(token TEXT PRIMARY KEY,kind TEXT NOT NULL,input TEXT NOT NULL,created INTEGER NOT NULL,state TEXT NOT NULL,result TEXT NOT NULL DEFAULT '')");
  d.execSQL("CREATE TABLE IF NOT EXISTS boards(t INTEGER PRIMARY KEY,data TEXT NOT NULL)");
  d.execSQL("CREATE TABLE IF NOT EXISTS kv(k TEXT PRIMARY KEY,v TEXT NOT NULL)");
  d.execSQL("CREATE INDEX IF NOT EXISTS memory_seen ON memories(first_seen)");
  if(!fresh)return;
  // Legacy whole-page records: first line becomes head, the rest incremental content; maintenance computes missing vectors.
  d.execSQL("UPDATE memories SET head=CASE WHEN instr(body,char(10))>0 THEN substr(body,1,instr(body,char(10))-1) ELSE body END,fresh=CASE WHEN instr(body,char(10))>0 THEN substr(body,instr(body,char(10))+1) ELSE '' END");
 }
 /** Everything versions 0.18 to 0.19 added on open without a version change. */
 private static void additions(SQLiteDatabase d){
  speakers(d);MemoryValidity.open(d);ForgetPolicy.open(d);ExplicitMemory.open(d);ScheduleDecisions.open(d);ImmediateRecall.open(d);d.execSQL("DROP TABLE IF EXISTS profiles");d.execSQL("CREATE TABLE IF NOT EXISTS profiles2(t INTEGER PRIMARY KEY,data TEXT NOT NULL)");d.execSQL("CREATE TABLE IF NOT EXISTS nudges(id INTEGER PRIMARY KEY AUTOINCREMENT,at INTEGER NOT NULL,kind TEXT NOT NULL,title TEXT NOT NULL,body TEXT NOT NULL,anchor TEXT NOT NULL DEFAULT '')");
  Set<String> nc=new HashSet<>();try(Cursor c=d.rawQuery("PRAGMA table_info(nudges)",null)){while(c.moveToNext())nc.add(c.getString(1));}
  for(String col:new String[]{"context","task","card","feedback"})if(!nc.contains(col))d.execSQL("ALTER TABLE nudges ADD COLUMN "+col+" TEXT NOT NULL DEFAULT ''");}
 static void createQueue(SQLiteDatabase d){d.execSQL("CREATE TABLE analysis_queue(id TEXT PRIMARY KEY,revision INTEGER NOT NULL,queued_at INTEGER NOT NULL,due_at INTEGER NOT NULL,attempts INTEGER NOT NULL DEFAULT 0,lease TEXT NOT NULL DEFAULT '',lease_until INTEGER NOT NULL DEFAULT 0)");}
}
