package android.os;
public class Handler {
 public static final java.util.concurrent.BlockingQueue<Runnable> queue=new java.util.concurrent.LinkedBlockingQueue<>();
 public Handler(Looper l){} public void post(Runnable r){queue.add(r);} public void postDelayed(Runnable r,long delay){}
 public void removeCallbacksAndMessages(Object token){}
 public static void next()throws Exception{Runnable r=queue.poll(5,java.util.concurrent.TimeUnit.SECONDS);if(r==null)throw new AssertionError("callback timed out");r.run();}
}
