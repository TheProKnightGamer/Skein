package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.function.IntConsumer;

/**
 * Read-only per-item work spread over the pool, in slices.
 *
 * <p>On 1.21.1 this class also threads the chunk tick's two walks over every
 * loaded chunk holder -- one for the ticking chunk, one for the broadcast.
 * 1.21.11's chunk tick makes neither: it visits only spawn candidates and
 * entity-ticking chunks, and broadcasts only the holders queued as changed.
 * What is left is the slicing helper the tracking pass shares, kept under this
 * name so {@link TrackingPass} is the same code on both versions.
 */
public final class ChunkScan {
    private ChunkScan() {}

    private static final java.util.concurrent.atomic.LongAdder SCANS = new java.util.concurrent.atomic.LongAdder();

    private static final java.util.concurrent.atomic.LongAdder TICKING_WALKS = new java.util.concurrent.atomic.LongAdder();

    /** Slice runs on the pool, for tests and benchmarks. */
    public static long scans() {
        return SCANS.sum();
    }

    /**
     * Below this many simulated chunks the chunk tick's walk is cheaper than
     * handing it out. Tests lower it.
     */
    public static volatile int minTickingChunks = 512;

    /**
     * The same for the walk that finds the spawning chunks. Each candidate costs
     * about half a microsecond -- a holder lookup and a test against every
     * player -- so below this many the walk is under a millisecond, and handing
     * it out saved less than waking the pool cost: on the bench's two-player
     * server it was a few percent more CPU for a tick no shorter. Tests lower it.
     */
    public static volatile int minSpawningChunks = 2048;

    /** Chunk-tick walks whose holders were looked up on the pool, for tests and benchmarks. */
    public static long tickingWalks() {
        return TICKING_WALKS.sum();
    }

    public static void countTickingWalk() {
        TICKING_WALKS.increment();
    }

    private static final java.util.concurrent.atomic.LongAdder TICKING_COMPARED = new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder TICKING_DIFFERED = new java.util.concurrent.atomic.LongAdder();

    /** Tests: compare every walk on the pool with the walk's own, not only the first few. */
    public static volatile boolean compareEveryWalk;

    /** Walks on the pool compared with the walk's own, and how many of them differed; for tests. */
    public static long tickingCompared() {
        return TICKING_COMPARED.sum();
    }

    public static long tickingDiffered() {
        return TICKING_DIFFERED.sum();
    }

    public static void countComparison(boolean same) {
        TICKING_COMPARED.increment();
        if (!same) {
            TICKING_DIFFERED.increment();
        }
    }

    public static boolean eligible() {
        return SkeinConfig.Live.enabled && SkeinConfig.Live.parallelChunkScan
                && Skein.pool() != null && Skein.pool().size() > 1;
    }

    /**
     * Implemented by {@code ChunkMap}: {@code forEachBlockTickingChunk}'s
     * chunks, in the order it visits them, with the holder lookups done on the
     * pool.
     *
     * <p>The walk goes through every simulated chunk's level, and for each one
     * that is entity-ticking looks its holder up in the visible map and asks
     * it for its ticking chunk. Two reads that nearly always miss the CPU cache,
     * for each of several hundred chunks per player: on a quiet server as much
     * as the random ticks the walk leads to. The levels are copied out in the
     * walk's own order, the lookups run on the pool, and the chunks are handed
     * back in that order; the chunk tick then visits them on the level-owning
     * thread as before.
     */
    public interface TickingWalk {
        /** Adds the chunks to {@code out}; false, adding nothing, when the walk is too small to hand out. */
        boolean skein$scanBlockTickingChunks(java.util.List<LevelChunk> out);

        /**
         * {@code collectSpawningChunks}'s chunks, in its order: the spawn
         * candidates whose holder has a ticking chunk and that a player is
         * close enough to, or that a ticket forces spawning in. The candidates
         * are read in the walk's own order and the lookups and the player
         * test run on the pool. False, adding nothing, when there are too few
         * to hand out.
         */
        boolean skein$scanSpawningChunks(java.util.List<LevelChunk> out);
    }

    /**
     * Runs {@code body} for every index below {@code size}, in slices on the
     * pool. Each helper runs as a worker of {@code level}, so whatever another
     * mod's code does from inside a look (a chunk ticket) is parked, and is
     * applied here afterwards in slice order.
     */
    public static void run(ServerLevel level, int size, IntConsumer body) {
        SCANS.increment();
        Slices.run(level, size, body);
    }

}
