package com.theproknightgamer.skein.core;

import net.minecraft.util.profiling.Profiler;
import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.util.Util;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.event.EventHooks;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Runs every {@code ServerLevel.tick} for one server tick concurrently, and
 * does not return until all of them have finished.
 *
 * <p>The barrier is the point. Dimensions overlap only within a single tick;
 * by the time the server thread moves on to connections, players and chunk
 * sending, every level is exactly one tick further along, same as vanilla. No
 * dimension can drift ahead of another, so nothing downstream has to reason
 * about a half-ticked world.
 *
 * <p>Event ordering is preserved on the server thread rather than inside the
 * workers: all {@code LevelTickEvent.Pre} fire before the phase opens and all
 * {@code Post} after it closes. Firing them from the workers would hand every
 * mod's tick listener a thread it has no reason to expect.
 *
 * <p>Only when there is something to overlap. On a server whose players are
 * all in the overworld, the nether and the end tick in a few hundredths of a
 * millisecond each, and what handing them to a worker saves the server thread
 * is at most that. What it costs is waking the worker: a few microseconds on an
 * idle machine, and on a busy one 70-150us a tick, the scheduler taking the
 * server thread's core away as it woke them. So while the levels other than the
 * busiest add up to less than twice what a batch's wakes have lately cost
 * ({@link SkeinPool#wakeNanos}), and to less than {@link #INLINE_BELOW_MILLIS},
 * they tick in turn on the server thread, in vanilla's order and each between
 * its own events; and side by side again once they pass four times that, or
 * {@link #THREAD_ABOVE_MILLIS} -- a player walking through a portal, a farm in
 * the nether coming into range. With {@code general.adaptive} off they always
 * tick side by side, as every phase then always runs in parallel.
 */
public final class DimensionTicker {
    private DimensionTicker() {}

    /** Handed back to the vanilla loop when Skein has already ticked the levels. */
    public static final ServerLevel[] NO_LEVELS = new ServerLevel[0];

    /** Below this, the levels other than the busiest together are never worth a worker; see the class comment. */
    static final double INLINE_BELOW_MILLIS = 0.15;
    /** Above this they always are. Apart from the first, so a level near the line does not change hands every tick. */
    static final double THREAD_ABOVE_MILLIS = 0.3;

    /** Whether the levels ticked in turn last tick, for having nothing to overlap. Server thread only. */
    private static boolean inTurn;

    /** Test switch: the levels tick in turn whatever their tick times. */
    public static volatile boolean forceInTurn;

    private static final Comparator<ServerLevel> HEAVIEST_FIRST =
            Comparator.comparingDouble((ServerLevel level) -> -TickMetrics.averageMillis(level.dimension()));

    private static volatile boolean phaseActive;
    private static final Set<ResourceKey<Level>> quarantined = ConcurrentHashMap.newKeySet();
    /** Levels whose tick reaches into other levels; they tick after the barrier. See {@link #reachedAcross}. */
    private static final Set<ResourceKey<Level>> reachesAcross = ConcurrentHashMap.newKeySet();
    private static final ConcurrentLinkedQueue<Runnable> pastBarrier = new ConcurrentLinkedQueue<>();

    /**
     * True while levels are ticking off the server thread. Read by
     * {@link com.theproknightgamer.skein.mixin.MinecraftServerMixin} to stop the server
     * thread servicing per-level chunk queues that a worker currently owns.
     */
    public static boolean phaseActive() {
        return phaseActive;
    }

    /**
     * Parks a write that lands on a level the calling thread does not own until
     * every level has stopped.
     *
     * <p>A per-cell {@link DeferredBuffer} is no help here, because it is
     * drained by its own level's coordinator while the level the write is aimed
     * at is still being ticked by somebody else. The dimension barrier is the
     * only point in the tick where that is not true of any level, so a tick that
     * reaches into another dimension -- a portal, in practice -- has to wait for
     * it.
     *
     * @return true when the action was parked, false when no phase is open and
     *         the caller should deal with it itself
     */
    public static boolean deferPastBarrier(Runnable action) {
        if (!phaseActive) {
            return false;
        }
        pastBarrier.add(action);
        return true;
    }

    /**
     * Whether the calling thread would be acting on a level it is not ticking
     * while dimensions tick in parallel: moving an entity out of {@code from}
     * or into {@code to} when either is somebody else's.
     */
    public static boolean crossesTickingLevel(Level from, Level to) {
        if (!phaseActive) {
            return false;
        }
        Level current = TickContext.current();
        return current != null && (from != current || to != current);
    }

    /** Whether the levels are ticking in turn for want of anything to overlap; see the class comment. */
    public static boolean inTurn() {
        return inTurn;
    }

    public static Set<ResourceKey<Level>> quarantined() {
        return quarantined;
    }

    /**
     * Whether {@code level} threw while ticking in parallel. A quarantined
     * level is serial in every sense, not only with respect to the other
     * dimensions: whatever raced there may just as well be inside it.
     */
    public static boolean isQuarantined(Level level) {
        return !quarantined.isEmpty() && quarantined.contains(level.dimension());
    }

    public static void clearQuarantine() {
        quarantined.clear();
        reachesAcross.clear();
    }

    /**
     * Records that {@code from}'s tick reached into {@code into} while both
     * were ticking -- which cannot be served safely -- and moves {@code from}
     * out of the parallel set: from the next tick it runs after the barrier,
     * where every other level has stopped. Unlike quarantine, its own in-level
     * phases keep running; nothing went wrong inside it.
     */
    public static void reachedAcross(Level from, Level into) {
        if (reachesAcross.add(from.dimension())) {
            Skein.LOGGER.warn("Skein: {} reached into {} while both were ticking in parallel (a command such as "
                            + "'execute in', or a mod that works on another dimension from this one's tick). {} now "
                            + "ticks after the other dimensions instead of beside them; the one request that did "
                            + "this was refused. /skein unquarantine puts it back.",
                    from.dimension().identifier(), into.dimension().identifier(), from.dimension().identifier());
        }
    }

    public static Set<ResourceKey<Level>> reachesAcross() {
        return reachesAcross;
    }

    /**
     * @param timeSync   the server's private day-time broadcast, which vanilla
     *                   runs inside the level loop every 20 ticks
     * @param recordTime writes into the server's per-dimension tick-time ring,
     *                   which {@code /neoforge tps} reads
     * @return true when Skein ticked the levels itself; false to fall through
     *         to the vanilla loop
     */
    public static boolean tickLevels(MinecraftServer server,
                                     ServerLevel[] levels,
                                     BooleanSupplier haveTime,
                                     Consumer<ServerLevel> timeSync,
                                     BiConsumer<ServerLevel, Long> recordTime) {
        // Before any level ticks, whichever way they tick: per-thread state that
        // only the server thread may build.
        AlternateCurrentCompat.prepare(server, levels);
        ItemMerging.refresh();
        SkeinPool pool = Skein.pool();
        if (pool == null || !SkeinConfig.Live.enabled || !SkeinConfig.Live.dimensions || levels.length < 2) {
            return false;
        }
        // ActiveProfiler is a plain ArrayList and HashMap behind an interface.
        // Rather than feed the workers a no-op profiler and hand back a profile
        // that quietly omits most of the server, stay serial for as long as
        // somebody is actually profiling.
        if (!(Profiler.get() instanceof InactiveProfiler)) {
            return false;
        }

        List<ServerLevel> parallel = new ArrayList<>(levels.length);
        List<ServerLevel> serial = new ArrayList<>(2);
        for (ServerLevel level : levels) {
            if (isExcluded(level)) {
                serial.add(level);
            } else {
                parallel.add(level);
            }
        }
        if (parallel.size() < 2) {
            // One parallel level means one worker doing the work while the
            // server thread waits: strictly worse than vanilla.
            return false;
        }
        // Heaviest first, by each level's recent tick time, and the server
        // thread runs the first (see SkeinPool#invokeAll(int, IntConsumer,
        // boolean)): the level with the most in-level work keeps every worker
        // for its own passes, and the busiest level stays on the thread vanilla
        // ticks it on. A stable sort, so ties keep the server's order.
        parallel.sort(HEAVIEST_FIRST);
        double others = 0.0;
        for (int i = 1; i < parallel.size(); i++) {
            others += TickMetrics.averageMillis(parallel.get(i).dimension());
        }
        double wake = pool.wakeNanos() / 1_000_000.0;
        double line = inTurn ? Math.min(THREAD_ABOVE_MILLIS, 4 * wake) : Math.min(INLINE_BELOW_MILLIS, 2 * wake);
        inTurn = forceInTurn || SkeinConfig.Live.adaptive && others < line;
        if (inTurn) {
            tickInTurn(server, levels, haveTime, timeSync, recordTime);
            return true;
        }

        long wallStart = Util.getNanos();

        if (server.getTickCount() % 20 == 0) {
            for (ServerLevel level : levels) {
                timeSync.accept(level);
            }
        }
        for (ServerLevel level : levels) {
            EventHooks.fireLevelTickPre(level, haveTime);
        }

        AtomicReference<Throwable> fatal = new AtomicReference<>();
        phaseActive = true;
        try {
            pool.invokeAll(parallel.size(), index -> tickOne(parallel.get(index), haveTime, recordTime, fatal), true);
        } finally {
            phaseActive = false;
        }

        // Everything one level's tick aimed at another, now that none of them
        // are running. Before the excluded levels tick, so a dimension pulled
        // out for safety still sees this tick's arrivals.
        for (Runnable action = pastBarrier.poll(); action != null; action = pastBarrier.poll()) {
            try {
                action.run();
            } catch (Throwable t) {
                Skein.LOGGER.error("Skein: deferred cross-level write failed", t);
            }
        }

        // Excluded levels tick on the server thread, after the barrier, so a
        // dimension pulled out for safety is never ticking next to one that is
        // not.
        for (ServerLevel level : serial) {
            tickOne(level, haveTime, recordTime, fatal);
        }

        for (ServerLevel level : levels) {
            EventHooks.fireLevelTickPost(level, haveTime);
        }

        TickMetrics.recordWall(Util.getNanos() - wallStart);

        Throwable throwable = fatal.get();
        if (throwable != null) {
            // Deliberately re-thrown here rather than on the worker: the server
            // thread is where vanilla's crash reporter expects to be, and it is
            // the only thread whose death actually stops the server.
            CrashReport report = CrashReport.forThrowable(throwable, "Exception ticking world (Skein parallel phase)");
            throw new ReportedException(report);
        }
        return true;
    }

    private static boolean isExcluded(ServerLevel level) {
        ResourceKey<Level> key = level.dimension();
        return quarantined.contains(key)
                || reachesAcross.contains(key)
                || SkeinConfig.Live.dimensionBlacklist.contains(key.identifier().toString());
    }

    /**
     * Vanilla's level loop, less the profiler (a profiled tick never gets
     * here): each level's tick between its own events, and a level that throws
     * crashes the server as it would there. But each level is entered as its
     * owner for its tick, as {@link #tickOne} enters it, so whatever asks who
     * owns a level -- the owner's chunk cache first of all -- answers as it does
     * when the levels tick side by side. Left to vanilla's loop, the overworld
     * of a quiet server lost that cache and ticked a seventh slower.
     */
    private static void tickInTurn(MinecraftServer server,
                                   ServerLevel[] levels,
                                   BooleanSupplier haveTime,
                                   Consumer<ServerLevel> timeSync,
                                   BiConsumer<ServerLevel, Long> recordTime) {
        for (ServerLevel level : levels) {
            if (server.getTickCount() % 20 == 0) {
                timeSync.accept(level);
            }
            EventHooks.fireLevelTickPre(level, haveTime);
            long start = Util.getNanos();
            TickContext.State previous = TickContext.enter(level, false, null);
            try {
                level.tick(haveTime);
            } catch (Throwable t) {
                CrashReport report = CrashReport.forThrowable(t, "Exception ticking world");
                level.fillReportDetails(report);
                throw new ReportedException(report);
            } finally {
                TickContext.exit(previous);
                long elapsed = Util.getNanos() - start;
                recordTime.accept(level, elapsed);
                TickMetrics.recordLevel(level.dimension(), elapsed);
            }
            EventHooks.fireLevelTickPost(level, haveTime);
        }
    }

    /**
     * Ticks one level on the calling thread, which for that long is the level's
     * thread in name too.
     *
     * <p>A level records the thread it was loaded on twice, in
     * {@code Level.thread} and in its chunk source's {@code mainThread}, and
     * vanilla's four readers of them already answer by ownership instead (see
     * {@code ServerChunkCacheMixin}). Other mods read the fields directly. C2ME
     * throws from the head of the chunk source's tick and from entity loading
     * when the caller is not the thread named there, refuses the level's random
     * to anyone else, and lets only that thread drain the level's queue while
     * it waits for a chunk -- anyone else blocks on a chunk that queue was
     * needed to finish. So the fields name whoever ticks the level, as
     * DimThread has them do, and go back to the server thread with the tick.
     * Inside an in-level pass they still name the level's owner, which the
     * pass's workers are not: they load no chunks and draw from randoms of
     * their own.
     */
    private static void tickOne(ServerLevel level,
                                BooleanSupplier haveTime,
                                BiConsumer<ServerLevel, Long> recordTime,
                                AtomicReference<Throwable> fatal) {
        long start = Util.getNanos();
        TickContext.State previous = TickContext.enter(level, false, null);
        Thread owner = Thread.currentThread();
        SkeinChunkSource chunkSource = (SkeinChunkSource) level.getChunkSource();
        Thread levelThread = ((SkeinLevel) level).skein$rebindThread(owner);
        Thread chunkThread = chunkSource.skein$rebindThread(owner);
        try {
            level.tick(haveTime);
        } catch (Throwable t) {
            if (SkeinRefusal.in(t)) {
                // Refused a reach into another level: that level is already
                // out of the parallel set, and this tick ends here.
                TickContext.resetBrackets();
                SkeinRefusal.swallowed(level.dimension(), t);
                return;
            }
            TickMetrics.recordFailure();
            if (SkeinConfig.Live.crashPolicy == SkeinConfig.CrashPolicy.RETHROW) {
                fatal.compareAndSet(null, t);
            } else {
                quarantined.add(level.dimension());
                Skein.LOGGER.error(
                        "Skein: {} threw while ticking in parallel and has been dropped back to serial ticking "
                                + "for the rest of this session. Set general.crashPolicy=RETHROW for a crash report instead.",
                        level.dimension().identifier(), t);
            }
        } finally {
            chunkSource.skein$rebindThread(chunkThread);
            ((SkeinLevel) level).skein$rebindThread(levelThread);
            TickContext.exit(previous);
            long elapsed = Util.getNanos() - start;
            recordTime.accept(level, elapsed);
            TickMetrics.recordLevel(level.dimension(), elapsed);
        }
    }
}
