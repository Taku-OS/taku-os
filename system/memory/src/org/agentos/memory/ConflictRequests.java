package org.agentos.memory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Main-thread owner. Only the latest read may paint. A write supersedes
 * reads and coalesces refreshes until its result has been handled. */
final class ConflictRequests implements AutoCloseable {
    private final ThreadPoolExecutor io=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1));
    private final Consumer<Runnable> main;
    private long generation;
    private boolean busy;
    private Runnable deferred;

    ConflictRequests(Consumer<Runnable> main){this.main=main;}

    <T> void submit(boolean refresh,Callable<T> work,Consumer<T> success,Consumer<Exception> failure){
        if(busy){
            if(refresh)deferred=()->submit(true,work,success,failure);
            return;
        }
        busy=!refresh;
        long ticket=++generation;
        io.getQueue().clear();
        io.execute(()->{
            try{
                T result=work.call();
                main.accept(()->complete(ticket,()->success.accept(result)));
            }catch(Exception error){
                main.accept(()->complete(ticket,()->failure.accept(error)));
            }
        });
    }

    private void complete(long ticket,Runnable apply){
        if(ticket!=generation)return;
        busy=false;
        Runnable pending=deferred;
        deferred=null;
        apply.run();
        if(pending!=null && ticket==generation)pending.run();
    }

    void pause(){
        ++generation;
        busy=false;
        deferred=null;
        io.getQueue().clear();
    }

    @Override public void close(){pause();io.shutdown();}
}
