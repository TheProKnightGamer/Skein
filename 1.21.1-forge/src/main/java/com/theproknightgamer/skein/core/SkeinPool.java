package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;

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
        private Throwable failure;
        /** Whether a worker has woken the others yet; see {@link #recruit}. A race wakes a worker or two more. */
        private volatile boolean recruited;

        Batch(int count, int runners, IntConsumer action, Thread waiter) {
            this.outstanding = new AtomicInteger(runners);
            this.count = count;
            this.runners = runners;
            this.action = action;
            this.waiter = waiter;
        }

        @Override
        public void run() {
            try {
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

        // Every index is claimed now, so a runner of this batch still in the
        // queue has nothing left to do: take them all back and count them out
        // in one sweep. Runners are only queued above, so none can appear later.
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
