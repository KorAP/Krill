package de.ids_mannheim.korap.util;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.apache.lucene.index.LeafReaderContext;

/**
 * Sums counts over a range of leaves, on up to
 * <tt>krill.search.threads</tt> threads.
 *
 * {@link #start} hands the leaves to idle workers of a pool shared by
 * all searches; {@link #join} lets the calling thread work on the
 * remaining leaves as well and returns the sum. With one thread (the
 * default), or when all workers are busy, the calling thread counts
 * the leaves alone. Nothing is queued, so a finished sum leaves no
 * tasks (holding the state of its search) behind.
 *
 * Every worker gets its own {@link Counter} from the supplier, so a
 * counter may hold state that is not thread-safe (e.g.
 * SpanWeights).
 */
public final class LeafSum {

    @FunctionalInterface
    public interface Counter {
        long[] count (LeafReaderContext leaf)
                throws IOException, QueryException;
    };

    private static ThreadPoolExecutor pool;
    private static int poolSize;

    private final List<LeafReaderContext> leaves;
    private final int width;
    private final Supplier<Counter> counters;
    private final AtomicBoolean stop;
    private final AtomicInteger next;
    private final List<Worker> workers = new ArrayList<>();

    // A pool worker; whoever claims it first (the worker when it
    // starts, or join when the worker has not started) owns it
    private static final class Worker {
        final AtomicBoolean claimed = new AtomicBoolean();
        Future<long[]> future;
    };


    private LeafSum (List<LeafReaderContext> leaves, int from, int width,
            Supplier<Counter> counters, AtomicBoolean stop) {
        this.leaves = leaves;
        this.width = width;
        this.counters = counters;
        this.stop = stop;
        this.next = new AtomicInteger(from);
    };


    /**
     * Start counting the leaves from index <tt>from</tt> on.
     *
     * @param width
     *            The length of the arrays the counters return.
     * @param stop
     *            Once set, no further leaves are counted (e.g. on
     *            timeout); may be <tt>null</tt>.
     */
    public static LeafSum start (List<LeafReaderContext> leaves, int from,
            int width, Supplier<Counter> counters, AtomicBoolean stop) {
        LeafSum sum = new LeafSum(leaves, from, width, counters,
                stop != null ? stop : new AtomicBoolean());
        int threads = Math.min(KrillProperties.searchThreads,
                leaves.size() - from);
        if (threads > 1) {
            ThreadPoolExecutor p = pool(KrillProperties.searchThreads);
            // The calling thread is the last worker (see join)
            for (int t = 1; t < threads; t++) {
                Worker w = new Worker();
                try {
                    w.future = p.submit(() -> w.claimed.compareAndSet(false,
                            true) ? sum.work() : null);
                }
                // No idle worker: the calling thread counts the rest
                catch (RejectedExecutionException e) {
                    break;
                };
                sum.workers.add(w);
            };
        };
        return sum;
    };


    /**
     * Sum all leaves from index <tt>from</tt> on.
     */
    public static long[] sum (List<LeafReaderContext> leaves, int from,
            int width, Supplier<Counter> counters)
            throws IOException, QueryException {
        return start(leaves, from, width, counters, null).join();
    };


    /**
     * Count the remaining leaves in the calling thread, wait for the
     * workers and return the sum.
     *
     * If counting a leaf fails, the other workers stop after their
     * current leaf, and the first failure is thrown once they are
     * done; counters that keep their own counts thus have the counts
     * of all other leaves counted so far.
     */
    public long[] join () throws IOException, QueryException {
        long[] total = new long[this.width];
        Throwable error = null;
        try {
            this.add(total, this.work());
        }
        catch (IOException | QueryException | RuntimeException e) {
            this.stop.set(true);
            error = e;
        };

        for (Worker w : this.workers) {
            // Not started yet: there are no leaves left for it
            if (w.claimed.compareAndSet(false, true))
                continue;
            try {
                this.add(total, w.future.get());
            }
            catch (InterruptedException e) {
                this.stop.set(true);
                Thread.currentThread().interrupt();
                if (error == null)
                    error = new IOException("Interrupted while counting", e);
            }
            catch (ExecutionException e) {
                this.stop.set(true);
                if (error == null)
                    error = e.getCause();
            };
        };

        if (error instanceof IOException)
            throw (IOException) error;
        if (error instanceof QueryException)
            throw (QueryException) error;
        if (error instanceof RuntimeException)
            throw (RuntimeException) error;
        if (error != null)
            throw new IOException(error);
        return total;
    };


    private void add (long[] total, long[] part) {
        for (int k = 0; k < this.width; k++)
            total[k] += part[k];
    };


    // Number of tasks waiting for a worker (always 0, see start)
    static int queued () {
        ThreadPoolExecutor p = pool;
        return p == null ? 0 : p.getQueue().size();
    };


    private long[] work () throws IOException, QueryException {
        long[] sum = new long[this.width];
        Counter counter = null;
        for (int n; !this.stop.get()
                && (n = this.next.getAndIncrement()) < this.leaves.size();) {
            if (counter == null)
                counter = this.counters.get();
            long[] part = counter.count(this.leaves.get(n));
            for (int k = 0; k < this.width; k++)
                sum[k] += part[k];
        };
        return sum;
    };


    // Tasks are handed to idle workers only (no queue); with all
    // workers busy, submit throws a RejectedExecutionException
    private static synchronized ThreadPoolExecutor pool (int size) {
        if (pool == null || poolSize != size) {
            if (pool != null)
                pool.shutdown();
            pool = new ThreadPoolExecutor(size, size, 0L,
                    TimeUnit.MILLISECONDS, new SynchronousQueue<Runnable>(),
                    r -> {
                        Thread t = new Thread(r, "krill-leaf-sum");
                        t.setDaemon(true);
                        return t;
                    });
            poolSize = size;
        };
        return pool;
    };
};
