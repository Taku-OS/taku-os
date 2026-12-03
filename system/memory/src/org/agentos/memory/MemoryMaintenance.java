package org.agentos.memory;
import android.app.job.*;
import android.content.*;
import org.json.JSONObject;
/**
 * Local cleanup, durable analysis-job recovery, home feed card upkeep, nightly organizing, the card pass after a Taku
 * conversation pauses, and the one-time read-back of earlier conversations. Never observes screens or invokes a model itself.
 */
public final class MemoryMaintenance extends JobService {
 static void schedule(Context c){JobScheduler j=c.getSystemService(JobScheduler.class);if(j.getPendingJob(4101)==null||j.getPendingJob(4101).getIntervalMillis()!=900000L)j.schedule(new JobInfo.Builder(4101,new ComponentName(c,MemoryMaintenance.class)).setPeriodic(900000L).setPersisted(true).build());}
 /** The card-only pass after a Taku conversation pauses: AnalysisJob uses 4102 and 4103. */
 static final int CARD_JOB=4104;
 static final long CARD_QUIET_MS=5*60000L;
 /**
  * After each message the user sends Taku: the card pass runs once no message has come for five minutes (a new message
  * replaces the pending job, so a long conversation waits until it pauses).
  */
 static void cardSoon(Context c){try{c.getSystemService(JobScheduler.class).schedule(new JobInfo.Builder(CARD_JOB,new ComponentName(c,MemoryMaintenance.class)).setMinimumLatency(CARD_QUIET_MS).setOverrideDeadline(CARD_QUIET_MS+10*60000L).build());}catch(Exception unavailable){android.util.Log.w("TakuMemory","Card pass not scheduled",unavailable);}}
 /** A card pass has something to read and is allowed: organizing is on, the last attempt did not just fail, and there is new content or read-back. */
 static boolean cardDue(MemoryStore s)throws Exception{
  if(!s.prefs.getBoolean("autoOrganize",true)||System.currentTimeMillis()-s.prefs.getLong("organizeFailedAt",0)<30*60000L)return false;
  if(s.cardBackfill().length()>0)return true;
  try(android.database.Cursor c=s.getReadableDatabase().rawQuery("SELECT 1 FROM memories WHERE first_seen>? AND speaker<>'assistant' LIMIT 1",new String[]{s.kvGet("profile2Cursor","0")})){return c.moveToFirst();}
 }
 /** Earlier Taku conversations are read back once, by the Broker (it holds the chat tasks); asked again an hour later if no answer came. */
 static void readBackChats(MemoryStore s){
  try{
   if(!s.chatImportWanted()||System.currentTimeMillis()-Long.parseLong(s.kvGet("chatImportAskedAt","0"))<3600000L)return;
   s.kvSet("chatImportAskedAt",""+System.currentTimeMillis());BrokerClient.call("importChats",new JSONObject());
  }catch(Exception brokerUnavailable){android.util.Log.w("TakuMemory","Earlier conversations not read back yet",brokerUnavailable);}
 }
 @Override public boolean onStartJob(JobParameters p){
  if(p.getJobId()==CARD_JOB){new Thread(()->{try{MemoryStore s=MemoryStore.get(this);if(cardDue(s))Organizer.startCard(this);}catch(Exception e){android.util.Log.w("TakuMemory","Card pass not started",e);}finally{jobFinished(p,false);}},"memory-card-job").start();return true;}
  new Thread(()->{try{MemoryStore s=MemoryStore.get(this);s.prune();s.changed();AnalysisJob.schedule(this);readBackChats(s);
  s.ensureKeywordIndex();   // Keyword search index added in 0.16; a no-op once it exists.
  try{s.ensureVectors();}catch(Exception ignored){}
  long now=s.now(); // Release builds use the system clock; isolated debug tests can advance the existing test clock.
  ProactiveNotice.tidyLater(this,s,now);   // Home cards: retract expired items and read reactions without waiting for nightly organization.
  if(s.prefs.getBoolean("autoOrganize",true)&&organizeDue(s,now))Organizer.start(this,0);}finally{jobFinished(p,false);}},"memory-retention").start();return true;}
 /** Nightly at 23:00; if that hour was missed (phone off, asleep, offline) at the next chance after it. A delete or correction asks for a rebuild right away. After a failure, wait 30 minutes. */
 static boolean organizeDue(MemoryStore s,long nowMs){
  if(nowMs-s.prefs.getLong("organizeFailedAt",0)<30*60000L)return false;
  if(s.kvGet("rebuildPending","0").equals("1"))return true;
  java.time.ZonedDateTime now=java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneId.systemDefault());
  java.time.ZonedDateTime boundary=now.withHour(23).withMinute(0).withSecond(0).withNano(0);if(now.getHour()<23)boundary=boundary.minusDays(1);
  return s.prefs.getLong("organizedAt",0)<boundary.toInstant().toEpochMilli();
 }
 @Override public boolean onStopJob(JobParameters p){return true;}
}
