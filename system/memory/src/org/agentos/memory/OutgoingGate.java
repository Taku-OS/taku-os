package org.agentos.memory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.Executor;
import org.agentos.notebook.LibraryAccess;

/**
 * The last question before content leaves Memory for the event bus, a notification or Home. It is made before the content is
 * written, so it knows what has been withdrawn since, and it is asked immediately before the call that cannot be taken back.
 */
final class OutgoingGate {
 /**
  * LOCKED means not now: nothing is withdrawn, and what has not been sent yet waits for the unlock. An event never waits:
  * its notification may be withdrawn meanwhile, or the listener gone, without anyone left to say so. A lock cancels it.
  */
 enum Verdict { SEND, CANCELLED, LOCKED }
 private enum Use { EVENT, REMINDER, HOME }

 private final MemoryStore store;
 private final Use use;
 private final long clearGeneration, nudge, locks=LibraryAccess.locks();
 private final Proactive.Capture capture;
 private final LocalDate evening;

 private OutgoingGate(MemoryStore store,Use use,long clearGeneration,long nudge,Proactive.Capture capture,LocalDate evening){
  this.store=store;this.use=use;this.clearGeneration=clearGeneration;this.nudge=nudge;this.capture=capture;this.evening=evening;
 }
 /** A notification passed on as an event. It needs no reminder switch, only that its text has not been cleared. */
 static OutgoingGate event(MemoryStore s){return new OutgoingGate(s,Use.EVENT,s.clearGeneration(),0,null,null);}
 /** A reminder about to be written. @param capture the notification it is about, or null */
 static OutgoingGate reminder(MemoryStore s,String kind,Proactive.Capture capture){
  return new OutgoingGate(s,Use.REMINDER,s.clearGeneration(),0,capture,kind.equals("evening")?today(s):null);
 }
 /** Cards already on Home that are to be published again. */
 static OutgoingGate home(MemoryStore s){return new OutgoingGate(s,Use.HOME,s.clearGeneration(),0,null,null);}
 /** The reminder now exists, so from here on it also has to go on existing. */
 OutgoingGate saved(long id){return new OutgoingGate(store,use,clearGeneration,id,capture,evening);}
 OutgoingGate onHome(){return new OutgoingGate(store,Use.HOME,clearGeneration,nudge,capture,evening);}

 private static LocalDate today(MemoryStore s){return Instant.ofEpochMilli(s.now()).atZone(ZoneId.systemDefault()).toLocalDate();}

 Proactive.Capture capture(){return capture;}
 /** Waits for a newer version of the notification on the queue it came from. True when {@code resume} will run there. */
 boolean defer(Executor queue,Runnable resume){return capture!=null && capture.defer(queue,resume);}

 /** May it be sent now? A bedtime brief speaks of tomorrow, so it is not sent once that day has come. */
 Verdict check(){
  Verdict now=standing();
  return now==Verdict.SEND && evening!=null && !evening.equals(today(store))?Verdict.CANCELLED:now;
 }
 /** May what has been sent stay? Never throws for a locked phone. */
 Verdict standing(){
  if(!LibraryAccess.readable(store.context))return locked();
  try{
   Verdict verdict=holds()?Verdict.SEND:Verdict.CANCELLED;
   return LibraryAccess.readable(store.context)?verdict:locked();
  }catch(RuntimeException failure){
   if(LibraryAccess.refused(failure))return locked();
   throw failure;
  }
 }
 private Verdict locked(){return use==Use.EVENT?Verdict.CANCELLED:Verdict.LOCKED;}
 /** For a step that {@link LibraryAccess#attempt} repeats after the unlock: false is final, locked is an exception. */
 boolean require(){return decided(check());}
 boolean requireStanding(){return decided(standing());}
 private static boolean decided(Verdict verdict){
  if(verdict==Verdict.LOCKED)throw new IllegalStateException(LibraryAccess.LOCKED);
  return verdict==Verdict.SEND;
 }
 private boolean holds(){
  // Events come from the notification listener's thread, which never waits for the store.
  if(use==Use.EVENT)return locks==LibraryAccess.locks() && clearGeneration==store.clearGeneration();
  synchronized(store){
   return clearGeneration==store.clearGeneration() && Proactive.enabled(store) && (use!=Use.HOME || store.feedOn())
           && (nudge==0 || store.hasNudge(nudge)) && (capture==null || capture.current(store));
  }
 }
 /** The notification itself was withdrawn, so the reminder goes too. A switch turned off only keeps it from being sent. */
 boolean sourceWithdrawn(){return capture!=null && !capture.current(store);}
}
