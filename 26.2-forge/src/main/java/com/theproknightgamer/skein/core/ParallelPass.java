package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.util.Util;
import net.minecraft.server.level.ServerLevel;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Runs a {@link Partition} through its passes: the grid's four, then the wide
 * grid's four.
 *
 * <p>One barrier per pass, the writes each pass parked applied in cell order
 * before the next pass opens, and whatever could not be placed run serially at
 * the end on the thread that owns the level. Every phase Skein parallelises --
 * entities, random-ticked chunks, block entities -- is this loop over a
 * different pile.
 *
 * <p>Flushing between passes rather than once at the end is not just tidiness.
 * A pass may spawn entities, schedule ticks or move sections, and the next pass
 * has to see a registry that is whole rather than one that is halfway through
 * being updated.
 *
 * <h2>Without the barriers</h2>
 *
 * <p>A barrier makes every pass wait for its slowest cell, and a cell cannot be
 * split: with a cell or two for each thread, the pool spends a third of an
 * entity phase waiting. A phase that asks for it ({@code ordered}) is run as
 * one batch instead, each cell starting once the cells of earlier passes that
 * it could reach have finished ({@link Partition#order},
 * {@link SkeinPool#invokeGraph}). Cells running at the same moment are as far
 * apart as cells of one pass, and cells that could touch run in pass order, so
 * the worlds a cell reads and writes are the ones it had. What it no longer has
 * is the earlier passes' parked writes applied before it starts: they are all
 * applied at the end, in the same pass and cell order. For entities that is
 * what a pass already does to its own cells -- a mob spawned in one is not
 * found by another until the barrier, a section transfer leaves the index one
 * section stale, a removed entity is hidden from queries until its teardown --
 * extended from the rest of the pass to the rest of the phase. The registry is
 * read-only for the whole of it, where it used to be read-only one pass at a
 * time.
 */
public final class ParallelPass {
    private ParallelPass() {}

    /** Below this a pass is cheaper to fold into the serial tail than to open a barrier for. */
    private static final int MIN_CELLS_PER_PASS = 2;
    private static final int MIN_ITEMS_PER_PASS = 24;
    /**
     * The same for a pass of the wide grid. What lands there is a mob with a long
     * follow range or something larger -- a villager's tick is several times a
     * cow's -- so fewer of them pay for the barrier.
     */
    private static final int MIN_WIDE_ITEMS_PER_PASS = 8;

    /**
     * @return true when the partition was run in parallel -- cells and serial
     *         tail both -- and false when it declined, leaving everything
     *         untouched for the caller to run itself
     */
    public static <T> boolean run(ServerLevel level,
                                  Partition<T> partition,
                                  Consumer<T> action,
                                  TickMetrics.Phase phase,
                                  String what) {
        return run(level, partition, action, phase, what, false);
    }

    /**
     * @param ordered run the cells as one batch, each waiting only for the
     *                cells it could reach, rather than pass by pass; see the
     *                class comment
     */
    public static <T> boolean run(ServerLevel level,
                                  Partition<T> partition,
                                  Consumer<T> action,
                                  TickMetrics.Phase phase,
                                  String what,
                                  boolean ordered) {
        SkeinPool pool = Skein.pool();
        if (pool == null) {
            return false;
        }
        // Only where a cell is worth a wake-up; see Partition#worthOrdering.
        ordered = ordered && (alwaysOrder || partition.worthOrdering());
        partition.fileWide(ordered ? Partition.orderedWideOffsets : 2);
        if (ordered && runOrdered(pool, level, partition, action, phase, what)) {
            return true;
        }
        for (int pass = 0; pass < Partition.PASSES; pass++) {
            if (!worthAPass(partition.pass(pass),
                    pass >= Partition.WIDE_PASS ? MIN_WIDE_ITEMS_PER_PASS : MIN_ITEMS_PER_PASS)) {
                partition.collapse(pass);
            }
        }
        int parallelCount = partition.sort();
        if (parallelCount == 0) {
            return false;
        }

        AtomicReference<Throwable> fatal = new AtomicReference<>();
        int cells = 0;
        int passes = 0;
        int deferred = 0;

        for (int pass = 0; pass < Partition.PASSES; pass++) {
            List<Partition.Cell<T>> group = partition.pass(pass);
            if (group.isEmpty()) {
                continue;
            }
            passes++;
            cells += group.size();

            long wallStart = Util.getNanos();
            pool.invokeAll(group.size(), index -> runCell(level, group.get(index), action, phase, what, fatal));
            TickMetrics.recordPhaseWall(phase, Util.getNanos() - wallStart);

            for (Partition.Cell<T> cell : group) {
                deferred += cell.deferred().drain(level);
            }

            Throwable throwable = fatal.get();
            if (throwable != null) {
                partition.release();
                throw new ReportedException(CrashReport.forThrowable(
                        throwable, "Exception ticking " + what + " (Skein " + phase.label() + " phase)"));
            }
        }

        partition.timed();
        List<T> serial = partition.serial();
        for (int i = 0; i < serial.size(); i++) {
            action.accept(serial.get(i));
        }

        TickMetrics.recordPhase(phase, passes, cells, parallelCount, serial.size(), deferred);
        return true;
    }

    /**
     * The whole partition as one batch; see the class comment.
     *
     * <p>No pass is folded into the serial tail for being small: a pass costs
     * no barrier here, and a lone cell runs beside the cells of other passes it
     * cannot reach.
     *
     * @return false, with nothing run, when there is no second cell to run
     *         beside the first or too many to order
     */
    private static <T> boolean runOrdered(SkeinPool pool,
                                          ServerLevel level,
                                          Partition<T> partition,
                                          Consumer<T> action,
                                          TickMetrics.Phase phase,
                                          String what) {
        int cellCount = 0;
        int passes = 0;
        for (int pass = 0; pass < Partition.PASSES; pass++) {
            int size = partition.pass(pass).size();
            cellCount += size;
            passes += size > 0 ? 1 : 0;
        }
        if (cellCount < MIN_CELLS_PER_PASS) {
            return false;
        }
        int parallelCount = partition.sort();
        SkeinPool.Graph graph = partition.graph();
        if (parallelCount < MIN_ITEMS_PER_PASS || !partition.order(graph)) {
            return false;
        }
        List<Partition.Cell<T>> cells = partition.ordered();
        ORDERED_RUNS.increment();

        AtomicReference<Throwable> fatal = new AtomicReference<>();
        long wallStart = Util.getNanos();
        pool.invokeGraph(graph, index -> {
            // Under RETHROW the tick is lost at the first failure; what is left only has to finish.
            if (fatal.get() == null) {
                runCell(level, cells.get(index), action, phase, what, fatal);
            }
        });
        TickMetrics.recordPhaseWall(phase, Util.getNanos() - wallStart);

        int deferred = 0;
        for (int i = 0; i < cells.size(); i++) {
            deferred += cells.get(i).deferred().drain(level);
        }

        Throwable throwable = fatal.get();
        if (throwable != null) {
            partition.release();
            throw new ReportedException(CrashReport.forThrowable(
                    throwable, "Exception ticking " + what + " (Skein " + phase.label() + " phase)"));
        }

        partition.timed();
        List<T> serial = partition.serial();
        for (int i = 0; i < serial.size(); i++) {
            action.accept(serial.get(i));
        }

        TickMetrics.recordPhase(phase, passes, cells.size(), parallelCount, serial.size(), deferred);
        return true;
    }

    /** Tests: run an ordered phase without barriers whatever its cells take. */
    public static volatile boolean alwaysOrder;

    private static final java.util.concurrent.atomic.LongAdder ORDERED_RUNS = new java.util.concurrent.atomic.LongAdder();

    /** Phases run without barriers between their passes, for the in-game suite. */
    public static long orderedRuns() {
        return ORDERED_RUNS.sum();
    }

    private static <T> boolean worthAPass(List<Partition.Cell<T>> cells, int minItems) {
        if (cells.size() < MIN_CELLS_PER_PASS) {
            // One cell is one task, which the pool runs on the caller anyway --
            // so it is the serial tail with a barrier bolted on.
            return false;
        }
        int count = 0;
        for (Partition.Cell<T> cell : cells) {
            count += cell.items().size();
        }
        return count >= minItems;
    }

    private static <T> void runCell(ServerLevel level,
                                    Partition.Cell<T> cell,
                                    Consumer<T> action,
                                    TickMetrics.Phase phase,
                                    String what,
                                    AtomicReference<Throwable> fatal) {
        long start = Util.getNanos();
        TickContext.Local local = TickContext.local();
        long hits = local.chunkHits;
        long misses = local.chunkMisses;
        long lockNanos = local.chunkLockNanos;
        TickContext.State previous = TickContext.enter(level, true, cell.deferred());
        try {
            List<T> items = cell.items();
            for (int i = 0; i < items.size(); i++) {
                local.ticking = items.get(i);
                try {
                    action.accept(items.get(i));
                } catch (Throwable t) {
                    if (SkeinRefusal.in(t)) {
                        TickContext.resetBrackets();
                        SkeinRefusal.swallowed(items.get(i), t);
                        continue;
                    }
                    TickMetrics.recordFailure();
                    if (SkeinConfig.Live.crashPolicy == SkeinConfig.CrashPolicy.RETHROW) {
                        fatal.compareAndSet(null, t);
                        return;
                    }
                    // One failure is not a reason to abandon the rest of the
                    // cell; vanilla would have crashed here, so say so loudly
                    // and carry on.
                    TickContext.resetBrackets();
                    Skein.LOGGER.error("Skein: {} threw during parallel {} tick in {}",
                            items.get(i), what, level.dimension().identifier(), t);
                    Demotions.threw(items.get(i), level, t);
                }
            }
        } finally {
            local.ticking = null;
            TickContext.exit(previous);
            TickMetrics.recordChunkAccess(local.chunkHits - hits, local.chunkMisses - misses,
                    local.chunkLockNanos - lockNanos);
            long took = Util.getNanos() - start;
            cell.nanos = took;
            TickMetrics.recordPhaseWork(phase, took);
        }
    }
}
