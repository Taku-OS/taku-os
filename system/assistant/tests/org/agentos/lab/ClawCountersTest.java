package org.agentos.lab;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.stream.IntStream;

public final class ClawCountersTest {
    public static void main(String[] args) throws Exception {
        for (boolean cancel : new boolean[]{true,false}) {
            var events = new ConcurrentLinkedQueue<String>();
            CountDownLatch end = new CountDownLatch(1);
            String terminal = cancel ? "clear" : "8:8:8:8";
            var progress = new ClawPipeline.Progress(8, event -> {
                events.add(event);
                if (event.endsWith(":" + terminal)) end.countDown();
            });
            progress.report();
            IntStream.rangeClosed(1,8).parallel().forEach(i -> {
                progress.update(i,true,false,false);
                progress.update(i,true,true,false);
                progress.update(i,true,true,false);
                if (!cancel || i != 4) progress.update(i,true,true,true);
            });
            progress.close();
            progress.update(4,true,true,true);
            assert end.getCount() == 0 : "closing a healthy writer must flush the last frame";
            String last = null;
            int[] prev = new int[3];
            for (String e : events) {
                assert e.matches("[a-f0-9]{8}:(clear|[0-8]:[0-8]:[0-8]:8)");
                last = e.substring(9);
                if (last.equals("clear")) continue;
                for (int k=0; k<3; k++) {
                    int val = last.charAt(2*k)-'0';
                    assert val >= prev[k] && (k==0 || val<=prev[k-1]);
                    prev[k]=val;
                }
            }
            assert terminal.equals(last);
        }
        System.out.println("PASS parallel model counters, duplicate updates, cancellation and late callbacks");
    }
}
