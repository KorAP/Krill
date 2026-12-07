package de.ids_mannheim.korap.util;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.apache.lucene.index.LeafReaderContext;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class TestLeafSum {

    // The counters below do not read the leaves
    private static List<LeafReaderContext> leaves (int n) {
        return Collections.nCopies(n, (LeafReaderContext) null);
    };

    @After
    public void reset () {
        KrillProperties.searchThreads = Runtime.getRuntime()
                .availableProcessors();
    };


    @Test
    public void busyWorkersLeaveNoTasks () throws Exception {
        KrillProperties.searchThreads = 4;
        CountDownLatch busy = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        LeafSum.Counter blocking = leaf -> {
            busy.countDown();
            try {
                release.await();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            };
            return new long[] { 1 };
        };
        try {
            // Occupy all four workers: three for the first sum, the
            // last idle one for the second
            LeafSum first = LeafSum.start(leaves(4), 0, 1, () -> blocking,
                    null);
            LeafSum second = LeafSum.start(leaves(4), 0, 1, () -> blocking,
                    null);
            assertTrue(busy.await(10, TimeUnit.SECONDS));

            // Counted in the calling threads, without queuing tasks
            for (int i = 0; i < 1000; i++)
                assertArrayEquals(new long[] { 4 }, LeafSum.sum(leaves(4), 0,
                        1, () -> leaf -> new long[] { 1 }));
            assertEquals(0, LeafSum.queued());

            release.countDown();
            assertArrayEquals(new long[] { 4 }, first.join());
            assertArrayEquals(new long[] { 4 }, second.join());
        }
        finally {
            release.countDown();
        };
    };
};
