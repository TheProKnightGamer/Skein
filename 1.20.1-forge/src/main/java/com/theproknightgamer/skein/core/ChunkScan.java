package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * The walks over every loaded chunk that the chunk tick makes, spread over the
 * pool.
 *
 * <p>{@code ServerChunkCache.tickChunks} looks at every chunk holder in the
 * level twice. First it asks each one for its ticking chunk to build the list
 * it loops over; last it asks each one to broadcast its changes, which almost
 * every one of them answers by reading three fields and returning. Neither look
 * does any work to speak of. Each one is a few reads that start from a holder
 * nothing has touched since the last tick, so nearly every read misses the CPU
 * cache and waits on memory. With a view distance of 32 that is some 4,500
 * holders: about a millisecond for the first walk and half that for the second,
 * as much as the rest of the chunk tick put together.
 *
 * <p>Memory waits overlap across cores, so both looks run on the pool, in
 * slices, and only read. The first records each holder's ticking chunk for the
 * loop to pick up in order; the second picks out the holders with something to
 * send. Everything that writes -- the loop, the spawner, the broadcasts
 * themselves -- still runs on the level-owning thread, in vanilla's order.
 *
 * <p>The holders themselves are kept as an array by {@code ChunkMap}
 * ({@link Visible}) and rebuilt only when vanilla replaces its map of them,
 * which it does whenever a chunk is added or dropped and at no other time. On a
 * server whose players stand still, iterating the linked map into a snapshot
 * every tick was a tenth of the level's tick on its own.
 *
 * <p>The third walk is the save sweep at the end of the chunk tick
 * ({@code ChunkMap.processUnloads}, before 1.21.2): each tick, while the tick
 * has time left, vanilla offers every holder to {@code saveChunkIfNeeded}, and
 * for nearly all of them the answer is a cooldown check or "nothing unsaved".
 * On a quiet server that was a quarter of the level's tick. The pool works out,
 * read-only, which holders that call could do anything for ({@link #maySave}),
 * and the sweep runs over just those, in order.
 */
public final class ChunkScan {
    private ChunkScan() {}

    /** Below this many holders the walk is cheaper than handing it out. Tests lower it. */
    public static volatile int minHolders = 1024;

    /**
     * The same for the save sweep, which costs several times more per holder
     * than the tick's walk: a cooldown lookup, a clock read and the chunk's own
     * flags. Tests lower it.
     */
    public static volatile int minSaveHolders = 512;

    private static final java.util.concurrent.atomic.LongAdder SCANS = new java.util.concurrent.atomic.LongAdder();

    private static final java.util.concurrent.atomic.LongAdder SAVE_SCANS = new java.util.concurrent.atomic.LongAdder();

    /** Walks run on the pool, for tests and benchmarks. */
    public static long scans() {
        return SCANS.sum();
    }

    /** Save sweeps whose holders were picked on the pool, for tests and benchmarks. */
    public static long saveScans() {
        return SAVE_SCANS.sum();
    }

    /** Implemented by {@code ServerChunkCache$ChunkAndHolder}, the loop's list entries. */
    public interface Entry {
        ChunkHolder skein$holder();

        LevelChunk skein$chunk();
    }

    /**
     * Implemented by {@code ChunkMap}: the holders in its visible map, in the
     * map's order, as an array that is rebuilt only when the map is replaced.
     * Entries past {@link #skein$visibleCount} are null.
     */
    public interface Visible {
        ChunkHolder[] skein$visibleHolders();

        int skein$visibleCount();

        /** The map the array was built from, for telling whether it has been replaced since. */
        Object skein$visibleSource();

        /**
         * Lets the array go, while the walks are not using it: held on, it
         * would keep the holders of a map long since replaced, and their
         * chunks, for as long as the walks stayed off.
         */
        void skein$forgetVisible();
    }

    /** Implemented by {@code SectionStorage}: what {@code flush(ChunkPos)} tests before writing. */
    public interface Dirt {
        LongLinkedOpenHashSet skein$dirty();

        LevelHeightAccessor skein$heightAccessor();
    }

    /**
     * Whether {@code ChunkMap.saveChunkIfNeeded(holder)} could do anything at
     * {@code now}: change a field, write a file, or answer true. False only
     * where vanilla's method returns false having changed nothing -- the holder
     * was not accessible since its last save, has no full chunk to save, is in its ten-second cooldown, or has nothing unsaved (its
     * chunk's flag and its points of interest) and would keep its
     * accessibility. Read-only, so the pool can ask it of every holder at once
     * while the level owner waits.
     *
     * <p>A holder of some other class is always offered: what its methods
     * answer is its own business.
     */
    public static boolean maySave(ChunkHolder holder, long now, Long2LongMap cooldowns, Dirt poi) {
        if (holder.getClass() != ChunkHolder.class) {
            return true;
        }
        if (!holder.wasAccessibleSinceLastSave()) {
            return false;
        }
        ChunkAccess chunk = holder.getChunkToSave().getNow(null);
        if (!(chunk instanceof ImposterProtoChunk) && !(chunk instanceof LevelChunk)) {
            return false;
        }
        ChunkPos pos = chunk.getPos();
        if (now < cooldowns.getOrDefault(pos.toLong(), -1L)) {
            return false;
        }
        // Past the cooldown vanilla calls save(), which writes whatever is
        // unsaved, and then refreshAccessibility(), which changes the holder
        // only if its chunk is no longer full.
        return chunk.isUnsaved()
                || !ChunkLevel.fullStatus(holder.getTicketLevel()).isOrAfter(FullChunkStatus.FULL)
                || hasDirtySection(poi, pos);
    }

    private static boolean hasDirtySection(Dirt poi, ChunkPos pos) {
        LongLinkedOpenHashSet dirty = poi.skein$dirty();
        if (dirty.isEmpty()) {
            return false;
        }
        LevelHeightAccessor height = poi.skein$heightAccessor();
        for (int y = height.getMinSection(); y < height.getMaxSection(); y++) {
            if (dirty.contains(SectionPos.asLong(pos.x, y, pos.z))) {
                return true;
            }
        }
        return false;
    }

    /** Implemented by {@code ChunkHolder}: vanilla's own test for having anything to broadcast. */
    public interface Changes {
        boolean skein$hasChangedSections();

        java.util.BitSet skein$skyChangedLightSectionFilter();

        java.util.BitSet skein$blockChangedLightSectionFilter();
    }

    public static boolean eligible() {
        return SkeinConfig.Live.enabled && SkeinConfig.Live.parallelChunkScan
                && Skein.pool() != null && Skein.pool().size() > 1;
    }

    /**
     * Runs {@code body} for every index below {@code size}, in slices on the
     * pool. Each helper runs as a worker of {@code level}, so whatever another
     * mod's code does from inside a look (a chunk ticket) is parked, and is
     * applied here afterwards in slice order.
     */
    public static void run(ServerLevel level, int size, IntConsumer body) {
        SCANS.increment();
        spread(level, size, body);
    }

    /** As {@link #run}, for the save sweep's question ({@link #maySave}). */
    public static void runSaveScan(ServerLevel level, int size, IntConsumer body) {
        SAVE_SCANS.increment();
        spread(level, size, body);
    }

    private static void spread(ServerLevel level, int size, IntConsumer body) {
        Slices.run(level, size, body);
    }

    /**
     * The loop's entries whose holders have something to broadcast, in the
     * loop's order. A holder is kept unless vanilla's {@code broadcastChanges}
     * would return at its first test -- no changed sections and no changed light
     * -- or its class overrides that method, which then decides for itself.
     */
    public static <E> List<E> changed(ServerLevel level, List<E> entries) {
        int size = entries.size();
        boolean[] keep = new boolean[size];
        run(level, size, i -> {
            // An entry some other mod put there is its own business: keep it.
            if (!(entries.get(i) instanceof Entry entry)) {
                keep[i] = true;
                return;
            }
            ChunkHolder holder = entry.skein$holder();
            keep[i] = OVERRIDES_BROADCAST.get(holder.getClass()) || hasChanges((Changes) holder);
        });
        List<E> changed = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            if (keep[i]) {
                changed.add(entries.get(i));
            }
        }
        return changed;
    }

    private static boolean hasChanges(Changes holder) {
        return holder.skein$hasChangedSections() || !holder.skein$skyChangedLightSectionFilter().isEmpty()
                || !holder.skein$blockChangedLightSectionFilter().isEmpty();
    }

    private static final ClassValue<Boolean> OVERRIDES_BROADCAST = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod(Srg.method("m_140054_") /* broadcastChanges */, LevelChunk.class).getDeclaringClass()
                        != ChunkHolder.class;
            } catch (NoSuchMethodException | LinkageError | RuntimeException unanswerable) {
                return true;
            }
        }
    };
}
