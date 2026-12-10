package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.IntConsumer;

/**
 * The worker pool, deliberately hand-rolled rather than a {@link
 * java.util.concurrent.ForkJoinPool}.
 *
 * <p>Two requirements rule the standard pools out. First, the submitting thread
 * has to <em>help</em>: a server with two dimensions and eight workers would
 * otherwise leave the server thread idle at the barrier while one worker does
 * all the work. Second, tasks carry level ownership, so any thread must be able
 * to run any task -- which the tasks themselves guarantee by entering and
 * leaving {@link TickContext} around their own body.
 *
 * <p>Each batch publishes up to one runner per worker plus the coordinator.
 * Runners claim task indices from a shared cursor, keeping the entire batch
 * available to every helper without allocating a queue node and wrapper per
 * task. Callers submit the longest task first, so the pile drains evenly.
 *
 * <p>Both waits -- the idle worker's and the coordinator's at the barrier -- spin
 * briefly before parking. A tick is a few milliseconds of work split into pieces
 * that often finish microseconds apart, and a barrier that parks immediately
 * pays a wakeup for every one of them. When the spin loses the race the park is
 * timed rather than indefinite, but the task that empties a batch also unparks
 * whoever is waiting on it: a pass whose tail is one long cell would otherwise
 * be noticed only when that timer next expired, well after the work stopped.
 *
 * <p>How long a worker spins is learned, per worker: doubled when a spin ends
 * with work in the queue, halved when it ends in a park. A worker that finishes
 * its cell early usually waits out the rest of the pass, and the gap to the next
 * batch is then longer than any spin worth paying for; measured on a quiet
 * server's tick, a fixed spin was half of everything the workers spent beyond
 * their actual work, and won no time. Where batches do follow each other within
 * microseconds, the spin grows back.
 *
 * <p>The coordinator wakes the workers one at a time and stops at the first wake
 * that takes it longer than {@link #SLOW_WAKE_NANOS}; the first worker to pick
 * the batch up then wakes whoever is still needed, one for every index nobody
 * has claimed by then ({@link #recruit}). Waking a parked thread is a system
 * call, a microsecond or two on an idle machine. On a machine with other work
 * to run it is where the scheduler gets to hand the coordinator's core to
 * someone else, and measured on a quiet server while the machine was busy, the
 * server thread spent 160-290us waking seven workers for each of a walk's
 * batches, and at a load of 34-41 two to three milliseconds: most of the walk,
 * which the workers did while it was still waking them, and two to six of the
 * seven found the batch already finished when they arrived. Now one slow wake
 * is the most a batch costs the coordinator.
 *
 * <p>A batch may also be a {@link Graph}: tasks that each wait on some of the
 * others, where a plain batch run pass after pass would wait at every pass for
 * its slowest task while the rest of the pool stood idle. See
 * {@link #invokeGraph}.
 */
public final class SkeinPool {
    /**
     * A wake that kept the coordinator this long has cost it its core for a
     * while; the rest are left to the first worker to arrive. See the class
     * comment. Measured on a busy machine, five wakes in six took under 20us and
     * the rest hundreds of microseconds to milliseconds; on four processors
     * shared with other work, every wake took 15-30us, and stopping at those
     * cost a tenth of a quiet server's tick.
     */
    private static final long SLOW_WAKE_NANOS = 100_000L;

    /** Some microseconds of spinning before a waiter gives up and parks; a worker's starting budget. */
    private static final int SPINS = 256;

    /** The bounds of a worker's learned spin; see the class comment. */
    private static final int MIN_SPINS = 8;
    private static final int MAX_SPINS = 1024;

    /**
     * How long a barrier may stay open before the pool assumes something is
     * wrong and says so.
     *
     * <p>A stalled barrier is the worst failure this design has, because it
     * looks exactly like the server hanging: no crash, no log, nothing to go
     * on. One thread that never returns from a task takes the whole tick loop
     * with it. Ten seconds is far longer than any legitimate tick, so crossing
     * it means a dump of every worker's stack is worth more than the silence.
     */
    private static final long STALL_NANOS = 10_000_000_000L;

    /**
     * One {@link #invokeAll} batch: how many runners are still outstanding,
     * which task to claim next, and who is waiting for every runner to exit.
     *
     * <p>The waiter is fixed before the tasks are queued, so a worker that
     * finishes the last one always has somebody to unpark and no completion can
     * fall between the two. The coordinator's park stays timed regardless --
     * losing the signal then costs latency rather than the barrier.
     */
    private static final class Batch implements Runnable {
        final AtomicInteger outstanding;
        final AtomicInteger next = new AtomicInteger();
        /** Wakes made for this batch, by the coordinator and the recruiter together; one per queued runner at most. */
        final AtomicInteger wakes = new AtomicInteger();
        final Thread waiter;
        final int count;
        final int runners;
        final IntConsumer action;
        /** The tasks' order, for a batch whose tasks wait on one another; null for a plain one. */
        final Graph graph;
        private Throwable failure;
        /** Whether a worker has woken the others yet; see {@link #recruit}. A race wakes a worker or two more. */
        private volatile boolean recruited;

        Batch(int count, int runners, IntConsumer action, Thread waiter) {
            this(count, runners, action, waiter, null);
        }

        Batch(int count, int runners, IntConsumer action, Thread waiter, Graph graph) {
            this.outstanding = new AtomicInteger(runners);
            this.count = count;
            this.runners = runners;
            this.action = action;
            this.waiter = waiter;
            this.graph = graph;
            // A graph calls its own helpers as its tasks become ready.
            this.recruited = graph != null;
        }

        @Override
        public void run() {
            try {
                if (this.graph != null) {
                    this.graph.work(this, false);
                    return;
                }
                for (int index; (index = this.next.getAndIncrement()) < this.count;) {
                    try {
                        this.action.accept(index);
                    } catch (Throwable error) {
                        // Keep the barrier closed until every runner exits,
                        // even if a task throws outside its phase's handler.
                        failed(error);
                    }
                }
            } finally {
                finished();
            }
        }

        private synchronized void failed(Throwable error) {
            if (this.failure == null) {
                this.failure = error;
            }
        }

        void rethrowFailure() {
            // The outstanding counter publishes every runner's writes.
            if (this.failure instanceof RuntimeException error) throw error;
            if (this.failure instanceof Error error) throw error;
            if (this.failure != null) throw new RuntimeException(this.failure);
        }

        void finished() {
            if (this.outstanding.decrementAndGet() == 0 && this.waiter != Thread.currentThread()) {
                // Not when the coordinator ran the last task itself: it is about
                // to read the counter anyway, and the permit would only be
                // swallowed by the next barrier's first park.
                LockSupport.unpark(this.waiter);
            }
        }
    }

    /**
     * Tasks that wait on one another: which must finish before which may start.
     *
     * <p>The caller fills one in -- {@link #begin}, then an {@link #edge} for
     * every pair that may not overlap -- and hands it to {@link #invokeGraph},
     * and may fill the same object in again for the next run; nothing is
     * allocated once its arrays have grown to the work. An edge always runs from
     * a lower index to a higher one, so the indices are a valid order by
     * themselves, and they are the priority too: of the tasks that are ready, a
     * runner takes the lowest.
     *
     * <p>What is ready is a bitmap, claimed with a compare-and-set; what a task
     * still waits on is a counter each of its predecessors decrements as it
     * finishes. Both are published by those atomic writes, so a task starts
     * having seen everything its predecessors wrote.
     */
    public static final class Graph {
        private static final VarHandle LONGS = MethodHandles.arrayElementVarHandle(long[].class);
        private static final VarHandle INTS = MethodHandles.arrayElementVarHandle(int[].class);

        private int count;
        private int[] edgeFrom = new int[256];
        private int[] edgeTo = new int[256];
        private int edges;
        /** Per task, how many tasks it still waits on; counted down as they finish. */
        private int[] waiting = new int[64];
        /** Each task's successors: {@code successors[successorStart[i] .. successorStart[i + 1])}. */
        private int[] successorStart = new int[65];
        private int[] successors = new int[256];
        private int[] cursor = new int[64];
        /** One bit per task that may start and has not been claimed. */
        private long[] ready = new long[1];
        /** Tasks not yet finished. */
        private final AtomicInteger remaining = new AtomicInteger();
        /** Runners looking for a task and finding none; a task made ready needs no new runner while one is. */
        private final AtomicInteger idle = new AtomicInteger();
        /** Whether the coordinator is parked for want of a ready task, and so worth an unpark. */
        private volatile boolean coordinatorWaiting;
        private SkeinPool pool;
        private int maxRunners;

        /** Starts over with {@code count} tasks and no edges. */
        public void begin(int count) {
            if (count < 0) {
                throw new IllegalArgumentException("Negative task count");
            }
            this.count = count;
            this.edges = 0;
        }

        public int count() {
            return this.count;
        }

        /** {@code after} may not start until {@code before} has finished. */
        public void edge(int before, int after) {
            if (before < 0 || before >= after || after >= this.count) {
                throw new IllegalArgumentException("Edge " + before + " -> " + after + " of " + this.count);
            }
            if (this.edges == this.edgeFrom.length) {
                this.edgeFrom = Arrays.copyOf(this.edgeFrom, this.edges * 2);
                this.edgeTo = Arrays.copyOf(this.edgeTo, this.edges * 2);
            }
            this.edgeFrom[this.edges] = before;
            this.edgeTo[this.edges] = after;
            this.edges++;
        }

        public int edges() {
            return this.edges;
        }

        /** The task edge {@code edge} runs from, and the one it runs to; for checking a graph. */
        int edgeFrom(int edge) {
            return this.edgeFrom[edge];
        }

        int edgeTo(int edge) {
            return this.edgeTo[edge];
        }

        /** Turns the edges into per-task lists and counters, and marks what can start at once. */
        private int open(SkeinPool pool, int maxRunners) {
            int n = this.count;
            if (this.waiting.length < n) {
                this.waiting = new int[Math.max(n, this.waiting.length * 2)];
                this.successorStart = new int[this.waiting.length + 1];
                this.cursor = new int[this.waiting.length];
            }
            if (this.successors.length < this.edges) {
                this.successors = new int[Math.max(this.edges, this.successors.length * 2)];
            }
            int words = (n + 63) >>> 6;
            if (this.ready.length < words) {
                this.ready = new long[Math.max(words, this.ready.length * 2)];
            }
            Arrays.fill(this.waiting, 0, n, 0);
            Arrays.fill(this.successorStart, 0, n + 1, 0);
            for (int e = 0; e < this.edges; e++) {
                this.successorStart[this.edgeFrom[e] + 1]++;
                this.waiting[this.edgeTo[e]]++;
            }
            // successorStart[i] becomes where i's successors begin, successorStart[n] the edge count.
            for (int i = 0; i < n; i++) {
                this.successorStart[i + 1] += this.successorStart[i];
            }
            System.arraycopy(this.successorStart, 0, this.cursor, 0, n);
            for (int e = 0; e < this.edges; e++) {
                this.successors[this.cursor[this.edgeFrom[e]]++] = this.edgeTo[e];
            }
            Arrays.fill(this.ready, 0, this.ready.length, 0L);
            int open = 0;
            for (int i = 0; i < n; i++) {
                if (this.waiting[i] == 0) {
                    this.ready[i >>> 6] |= 1L << i;
                    open++;
                }
            }
            this.idle.set(0);
            this.pool = pool;
            this.maxRunners = maxRunners;
            // Last: this publishes everything above to the runners.
            this.remaining.set(n);
            return open;
        }

        /** Claims the lowest task that is ready, or -1. */
        private int poll() {
            long[] ready = this.ready;
            for (int word = 0, words = (this.count + 63) >>> 6; word < words; word++) {
                for (long bits = (long) LONGS.getVolatile(ready, word); bits != 0L;
                     bits = (long) LONGS.getVolatile(ready, word)) {
                    long bit = Long.lowestOneBit(bits);
                    if (LONGS.compareAndSet(ready, word, bits, bits & ~bit)) {
                        return (word << 6) + Long.numberOfTrailingZeros(bit);
                    }
                }
            }
            return -1;
        }

        /** How many tasks are ready and unclaimed. */
        private int open() {
            int open = 0;
            for (int word = 0, words = (this.count + 63) >>> 6; word < words; word++) {
                open += Long.bitCount((long) LONGS.getVolatile(this.ready, word));
            }
            return open;
        }

        /**
         * One runner's part of the graph: take what is ready until nothing is,
         * or, for the coordinator, until every task has finished.
         *
         * <p>A worker that finds nothing ready -- everything left waits on a task
         * some other runner holds -- looks a little longer and then leaves, back
         * to the pool, where another level's batch may want it; {@link #finish}
         * calls a runner back for every task it makes ready that nobody is
         * looking for. The coordinator has nowhere else to be, and waits.
         */
        void work(Batch batch, boolean coordinator) {
            int spins = 0;
            boolean looking = false;
            long opened = 0L;
            boolean reported = false;
            while (this.remaining.get() > 0) {
                int task = poll();
                if (task < 0) {
                    if (!looking) {
                        looking = true;
                        this.idle.incrementAndGet();
                    }
                    if (++spins < SPINS) {
                        Thread.onSpinWait();
                        continue;
                    }
                    // Counted out before the last look: whoever makes a task
                    // ready after it sees nobody looking and calls a runner.
                    looking = false;
                    this.idle.decrementAndGet();
                    task = poll();
                    if (task < 0) {
                        if (!coordinator) {
                            return;
                        }
                        this.coordinatorWaiting = true;
                        // Looked once more with the flag up: a task made ready before it is not waited out.
                        task = poll();
                        if (task < 0 && this.remaining.get() > 0) {
                            LockSupport.parkNanos(this, 50_000L);
                        }
                        this.coordinatorWaiting = false;
                        if (task >= 0) {
                            spins = 0;
                            opened = 0L;
                            run(batch, task);
                            continue;
                        }
                        if (opened == 0L) {
                            opened = System.nanoTime();
                        } else if (!reported && System.nanoTime() - opened > STALL_NANOS) {
                            reported = true;
                            this.pool.reportStall(batch.outstanding.get());
                        }
                        continue;
                    }
                } else if (looking) {
                    looking = false;
                    this.idle.decrementAndGet();
                }
                spins = 0;
                opened = 0L;
                run(batch, task);
            }
            if (looking) {
                this.idle.decrementAndGet();
            }
        }

        private void run(Batch batch, int task) {
            try {
                batch.action.accept(task);
            } catch (Throwable error) {
                // What waits on this task must still be let go, or the barrier never closes.
                batch.failed(error);
            }
            finish(batch, task);
        }

        /** Lets go of what waited on {@code task}, and calls a runner for each one nobody is free to take. */
        private void finish(Batch batch, int task) {
            int made = 0;
            for (int at = this.successorStart[task], end = this.successorStart[task + 1]; at < end; at++) {
                int next = this.successors[at];
                if ((int) INTS.getAndAdd(this.waiting, next, -1) == 1) {
                    LONGS.getAndBitwiseOr(this.ready, next >>> 6, 1L << next);
                    made++;
                }
            }
            // This runner takes one itself, and each runner already looking takes one.
            for (int spare = made - 1 - this.idle.get(); spare > 0; spare--) {
                if (!this.pool.call(batch, this.maxRunners)) {
                    // Every runner it may have is out; the coordinator may be the one waiting.
                    if (this.coordinatorWaiting) {
                        LockSupport.unpark(batch.waiter);
                    }
                    break;
                }
            }
            if (this.remaining.decrementAndGet() == 0 && this.coordinatorWaiting) {
                LockSupport.unpark(batch.waiter);
            }
        }
    }

    private final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();
    private final TickContext.Worker[] workers;
    /**
     * The most threads a batch runs on, the coordinator included: never more
     * than the processors this JVM may use, however many workers were asked
     * for. More runners than that cannot run at once, and waking them only has
     * the scheduler take turns between the coordinator and its own workers --
     * with eight workers on four processors, each a few per cent slower a tick
     * than with three. The rest of the workers stay parked.
     */
    private final int maxRunners;
    private volatile boolean running = true;
    /** See {@link #wakeNanos}. Updated without a lock by every coordinator; a lost update costs nothing. */
    private volatile long wakeNanos;

    public SkeinPool(int threads) {
        this.workers = new TickContext.Worker[threads];
        this.maxRunners = Math.max(2, Math.min(threads + 1, Runtime.getRuntime().availableProcessors()));
        for (int i = 0; i < threads; i++) {
            // "Server" in the name: Cupboard queues an entity added from any thread whose name
            // lacks it until the next add on one that has it, which under Skein may never come.
            TickContext.Worker worker = new TickContext.Worker(this::workerLoop, "Skein Server Worker #" + i);
            this.workers[i] = worker;
            worker.start();
        }
    }

    public int size() {
        return this.workers.length;
    }

    /** The most threads one batch runs on, the coordinator included. */
    public int runners() {
        return this.maxRunners;
    }

    /** The worker threads, for per-thread state another mod needs built ahead of a pass. */
    public Thread[] threads() {
        return this.workers.clone();
    }

    private void workerLoop() {
        while (this.running) {
            Runnable task = this.queue.poll();
            if (task == null) {
                awaitWork();
                continue;
            }
            if (task instanceof Batch batch) {
                recruit(batch);
            }
            try {
                task.run();
            } catch (Throwable t) {
                // A task that throws past its own handler must not take the
                // worker down with it, or the pool silently shrinks to nothing
                // and the barrier waits forever.
                Skein.LOGGER.error("Skein worker caught an unhandled throwable", t);
            }
        }
    }

    private void awaitWork() {
        TickContext.Worker self = (TickContext.Worker) Thread.currentThread();
        int budget = self.spinBudget;
        for (int i = 0; i < budget; i++) {
            if (!this.queue.isEmpty() || !this.running) {
                self.spinBudget = Math.min(MAX_SPINS, budget << 1);
                return;
            }
            Thread.onSpinWait();
        }
        self.spinBudget = Math.max(MIN_SPINS, budget >> 1);
        // Published before the queue is re-checked, and read by the wakes after the
        // tasks are enqueued. Whichever of the two goes second sees the other,
        // so a worker cannot sleep through a batch it was told about.
        self.parked = true;
        try {
            if (this.queue.isEmpty() && this.running) {
                // Timed anyway: a permit left over from an earlier wakeup would
                // otherwise be the only thing standing between this worker and a
                // batch, and 50ms of idle latency is invisible next to a tick.
                LockSupport.parkNanos(this, TimeUnit.MILLISECONDS.toNanos(50));
            }
        } finally {
            self.parked = false;
        }
    }

    /**
     * Runs every task and returns once all of them have finished.
     *
     * <p>The caller participates, so a batch never waits on threads that are
     * busy elsewhere -- with two dimensions and eight workers the server thread
     * would otherwise sit at the barrier while one worker did all the work.
     *
     * <p>It participates in its own batch and nobody else's. Taking whatever
     * the queue held next once let a level's coordinator, waiting at its own
     * entity barrier, pick up another level's cells -- or another dimension's
     * whole tick -- and run it nested inside its own pass: its barrier stayed
     * open for the length of somebody else's work, the governor booked that
     * work as its own, and per-thread state filed for one level was read back
     * for another. Liveness does not need the stealing either. Once the
     * caller has claimed the last index, a runner of this batch still sitting
     * in the queue has nothing left to do, so the caller takes it back out and
     * counts it done instead of waiting for a worker to get round to it.
     */
    public void invokeAll(List<Runnable> tasks) {
        invokeAll(tasks.size(), index -> tasks.get(index).run());
    }

    /** Runs indexed work without constructing a list of capturing task lambdas. */
    public void invokeAll(int count, IntConsumer action) {
        invokeAll(count, action, false);
    }

    /**
     * As {@link #invokeAll(int, IntConsumer)}, and with {@code callerFirst} the
     * caller runs index 0 itself, whoever else is awake.
     *
     * <p>Otherwise index 0 goes to whichever runner reaches the cursor first,
     * and the caller is the one waking the others, so a woken worker often
     * wins it. For the cells of a pass that does not matter. For dimensions it
     * does: the levels are ordered heaviest first, and the heaviest one on a
     * worker leaves the server thread with a light level and then nothing to
     * do -- it helps only its own batch -- while the heavy level's own passes
     * run with one runner fewer.
     */
    public void invokeAll(int count, IntConsumer action, boolean callerFirst) {
        if (count < 0) {
            throw new IllegalArgumentException("Negative task count");
        }
        if (count == 0) {
            return;
        }
        if (count == 1) {
            action.accept(0);
            return;
        }

        int runners = Math.min(count, this.maxRunners);
        Batch batch = new Batch(count, runners, action, Thread.currentThread());
        if (callerFirst) {
            // Claimed before any worker can see the batch.
            batch.next.set(1);
        }
        // One runner is the caller itself; the rest go to the workers, and the
        // first of them to arrive wakes any the caller did not (recruit).
        for (int i = 1; i < runners; i++) {
            this.queue.add(batch);
        }
        long waking = wakeUntilSlow(batch);
        if (waking >= 0) {
            long average = this.wakeNanos;
            // An eighth of each batch, and one slow wake counts for at most four
            // times the average: the scheduler is sometimes slow on any machine.
            this.wakeNanos = average == 0 ? Math.max(1L, waking)
                    : average + ((Math.min(waking, average * 4) - average) >> 3);
        }
        if (callerFirst) {
            try {
                action.accept(0);
            } catch (Throwable error) {
                batch.failed(error);
            }
        }
        batch.run();
        await(batch);
    }

    /**
     * The end of a batch, on its coordinator: every task is claimed -- for a
     * graph, finished -- so the runners still out are the ones on other threads.
     */
    private void await(Batch batch) {
        // A runner of this batch still in the queue has nothing left to do:
        // take them all back and count them out in one sweep. Runners are only
        // queued before this point, so none can appear later.
        while (this.queue.remove(batch)) {
            batch.finished();
        }

        int spins = 0;
        long opened = System.nanoTime();
        boolean reported = false;
        while (batch.outstanding.get() > 0) {
            // Every remaining runner is on another thread, so this is the tail
            // of the pass and the only question is how cheaply we can notice
            // it end.
            if (++spins < SPINS) {
                Thread.onSpinWait();
            } else {
                LockSupport.parkNanos(this, 50_000L);
                if (!reported && System.nanoTime() - opened > STALL_NANOS) {
                    reported = true;
                    reportStall(batch.outstanding.get());
                }
            }
        }
        batch.rethrowFailure();
    }

    /**
     * Runs every task of {@code graph}, each once all the tasks it waits on
     * have finished, and returns once all of them have.
     *
     * <p>For work split into passes where a task of one pass conflicts with only
     * a few tasks of the passes before it. Run as one batch per pass, every pass
     * waits for its slowest task -- one large cell, or any cell on a thread the
     * machine took away for a moment -- with the rest of the pool idle; measured
     * on a crowded level, the passes of an entity phase took 13 ms where their
     * work spread over the pool was 8, and under other load on the machine 20
     * where it was 12. Here a task starts as soon as the ones it actually
     * conflicts with are done, whatever pass they were in, so one slow task
     * holds back its neighbours and nobody else.
     *
     * <p>As with {@link #invokeAll}, the caller takes part, a task that throws
     * does not stop the rest, and the first failure is rethrown at the end.
     */
    public void invokeGraph(Graph graph, IntConsumer action) {
        int count = graph.count();
        if (count == 0) {
            return;
        }
        int open = graph.open(this, Math.min(count, this.maxRunners));
        if (open == 0) {
            throw new IllegalStateException("No task of the graph can start");
        }
        int runners = Math.min(open, this.maxRunners);
        Batch batch = new Batch(count, runners, action, Thread.currentThread(), graph);
        for (int i = 1; i < runners; i++) {
            this.queue.add(batch);
        }
        if (runners > 1) {
            long waking = wakeUntilSlow(batch);
            if (waking >= 0) {
                long average = this.wakeNanos;
                this.wakeNanos = average == 0 ? Math.max(1L, waking)
                        : average + ((Math.min(waking, average * 4) - average) >> 3);
            }
        }
        graph.work(batch, true);
        // The coordinator's own share, counted out as a worker's is in Batch.run.
        batch.outstanding.decrementAndGet();
        await(batch);
    }

    /**
     * Calls one more runner to {@code batch}, unless it already has
     * {@code maxRunners} that have not left: a runner is queued and a parked
     * worker woken for it. Only from inside the batch, before its last task
     * finishes, so the coordinator cannot have stopped counting runners yet.
     *
     * @return false when the batch has all the runners it may
     */
    private boolean call(Batch batch, int maxRunners) {
        for (int outstanding = batch.outstanding.get();; outstanding = batch.outstanding.get()) {
            if (outstanding >= maxRunners) {
                return false;
            }
            if (batch.outstanding.compareAndSet(outstanding, outstanding + 1)) {
                break;
            }
        }
        this.queue.add(batch);
        for (TickContext.Worker worker : this.workers) {
            if (worker.parked && worker.takeParked()) {
                LockSupport.unpark(worker);
                break;
            }
        }
        // With nobody parked, a worker still looking for work finds it in the queue.
        return true;
    }

    /**
     * Dumps what every worker is doing. Called once per stalled barrier, from
     * the thread that is stuck waiting on it, so the log names both the waiter
     * and whatever it is waiting for.
     */
    private void reportStall(int outstanding) {
        Skein.LOGGER.error("Skein: a parallel phase has been open for over {}s with {} "
                        + "runner(s) still active. The server is not going to recover on its own; the stacks "
                        + "below are every Skein worker at the moment it stalled.",
                STALL_NANOS / 1_000_000_000L, outstanding);
        // Names, and demotes, whatever the stuck threads are ticking.
        TickContext.reportStuck(this.workers);
        for (TickContext.Worker worker : this.workers) {
            StackTraceElement[] stack = worker.getStackTrace();
            if (stack.length == 0) {
                continue;
            }
            StringBuilder builder = new StringBuilder(worker.getName())
                    .append(" (").append(worker.getState()).append(')');
            for (StackTraceElement frame : stack) {
                builder.append("\n\tat ").append(frame);
            }
            Skein.LOGGER.error(builder.toString());
        }
        Thread self = Thread.currentThread();
        StringBuilder builder = new StringBuilder(self.getName()).append(" (waiting at the barrier)");
        for (StackTraceElement frame : self.getStackTrace()) {
            builder.append("\n\tat ").append(frame);
        }
        Skein.LOGGER.error(builder.toString());
    }

    /**
     * The first time one of a batch's runners reaches a worker, wakes one
     * worker for each index nobody has claimed yet, less the one this worker
     * is about to take, and no more than the batch has runners nobody has woken
     * a worker for. By then the coordinator has been at the batch for as long
     * as a wake takes, so what is left is the work it could use help with --
     * for a batch of a few microseconds, nothing.
     */
    private void recruit(Batch batch) {
        if (batch.recruited) {
            return;
        }
        batch.recruited = true;
        int spare = batch.count - batch.next.get() - 1;
        for (TickContext.Worker worker : this.workers) {
            if (spare <= 0) {
                return;
            }
            int woke = wakeFor(batch, worker);
            if (woke < 0) {
                return;
            }
            spare -= woke;
        }
    }

    /**
     * Wakes a parked worker for each of the batch's queued runners, and stops
     * after the first wake that keeps this thread longer than
     * {@link #SLOW_WAKE_NANOS}.
     *
     * @return how long the waking took, or -1 if it woke nobody
     */
    private long wakeUntilSlow(Batch batch) {
        long spent = -1L;
        for (TickContext.Worker worker : this.workers) {
            long start = System.nanoTime();
            int woke = wakeFor(batch, worker);
            if (woke < 0) {
                break;
            }
            if (woke == 0) {
                continue;
            }
            long took = System.nanoTime() - start;
            spent = Math.max(0L, spent) + took;
            if (took > SLOW_WAKE_NANOS) {
                break;
            }
        }
        return spent;
    }

    /**
     * Wakes {@code worker} for {@code batch} if it is parked and the batch has
     * a runner queued that nobody has woken a worker for yet. The coordinator
     * and the recruiter wake at the same time, so both the worker and the
     * runner are claimed: a worker woken twice would leave a runner without one.
     *
     * @return 1 if it woke the worker, 0 if the worker was not parked or another
     *         thread took it first, -1 if every runner already has a worker
     */
    private static int wakeFor(Batch batch, TickContext.Worker worker) {
        if (!worker.parked) {
            return 0;
        }
        for (int wakes = batch.wakes.get();; wakes = batch.wakes.get()) {
            if (wakes >= batch.runners - 1) {
                return -1;
            }
            if (batch.wakes.compareAndSet(wakes, wakes + 1)) {
                break;
            }
        }
        if (!worker.takeParked()) {
            batch.wakes.decrementAndGet();
            return 0;
        }
        LockSupport.unpark(worker);
        return 1;
    }

    /**
     * What waking the workers has lately cost a coordinator per batch, in
     * nanoseconds: a few thousand on an idle machine, and on a busy one up to a
     * slow wake's worth (see the class comment). For deciding whether a piece of
     * work is worth handing out at all; zero until the pool has woken anyone.
     */
    public long wakeNanos() {
        return this.wakeNanos;
    }

    public void shutdown() {
        this.running = false;
        // Not cleared: a coordinator still inside invokeAll takes its own
        // unclaimed runners back off the queue, and one that found them gone
        // would wait for runners nobody will ever start.
        for (TickContext.Worker worker : this.workers) {
            worker.parked = false;
            LockSupport.unpark(worker);
            worker.interrupt();
        }
    }
}
