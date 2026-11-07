package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.LookupTickets;
import com.theproknightgamer.skein.compat.mixin.ChunkMapInvoker;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * The chunk tick's walks on the pool against the walks themselves, every tick
 * of the stress run: the loop's list holds the holders and chunks a serial walk
 * finds, in the same order, and after the broadcast no holder in it has
 * anything left to send. And the save sweep: after it, vanilla's own
 * {@code saveChunkIfNeeded} is run on every holder the sweep was not offered,
 * and must save nothing and change nothing. And every parked lookup ticket
 * dropped as a repeat must already be in its chunk's set.
 */
public final class ChunkScanVerification {
    private ChunkScanVerification() {}

    private static volatile boolean active;
    private static int previousMin;
    private static long scansBefore;
    private static int walks;
    private static int broadcasts;
    private static int dirty;
    private static int entries;
    private static int toggles;
    private static int previousSaveMin;
    private static long saveScansBefore;
    private static boolean sweeping;
    private static final java.util.Set<ChunkHolder> OFFERED =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private static int sweepSaves;
    private static long sweepScansAtStart;
    private static int sweeps;
    private static int sweepsChecked;
    private static long offered;
    private static long saved;
    private static long skippedChecked;
    private static long repeatsBefore;
    private static long missingBefore;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void start(ServerLevel level) {
        previousMin = ChunkScan.minHolders;
        // The test world is small; take the pool path at any size.
        ChunkScan.minHolders = 1;
        previousSaveMin = ChunkScan.minSaveHolders;
        ChunkScan.minSaveHolders = 1;
        scansBefore = ChunkScan.scans();
        saveScansBefore = ChunkScan.saveScans();
        LookupTickets.count = true;
        repeatsBefore = LookupTickets.repeats();
        missingBefore = LookupTickets.missing();
        active = true;
    }

    public static boolean active(ServerLevel level) {
        return active && level.dimension() == Level.OVERWORLD;
    }

    /** Leaves changes in several ticking chunks for the next broadcast to send. */
    static void beforeTick(ServerLevel level) {
        if (!active) return;
        boolean glass = (++toggles & 1) == 1;
        for (int i = 0; i < 4; i++) {
            BlockPos pos = new BlockPos((4 + 16 * i) * 16 + 8, 200, 4 * 16 + 8);
            level.setBlock(pos, glass ? Blocks.GLASS.defaultBlockState() : Blocks.AIR.defaultBlockState(), 3);
        }
    }

    /** At the shuffle: the list the loop is about to use, against a serial walk made now. */
    public static void checkWalk(ChunkMap chunkMap, List<?> list) {
        List<ChunkHolder> holders = new ArrayList<>();
        List<LevelChunk> chunks = new ArrayList<>();
        for (ChunkHolder holder : ((ChunkMapInvoker) chunkMap).skeinTest$getChunks()) {
            LevelChunk chunk = tickingChunk(holder);
            if (chunk != null) {
                holders.add(holder);
                chunks.add(chunk);
            }
        }
        check(list.size() == holders.size(), "walk found " + list.size() + " ticking chunks, a serial walk "
                + holders.size());
        for (int i = 0; i < list.size(); i++) {
            ChunkScan.Entry entry = (ChunkScan.Entry) list.get(i);
            check(entry.skein$holder() == holders.get(i) && entry.skein$chunk() == chunks.get(i),
                    "walk entry " + i + " differs from a serial walk's");
            if (changes(entry.skein$holder())) dirty++;
        }
        entries += list.size();
        walks++;
    }

    /**
     * What the loop's {@code getTickingChunk} call answers for {@code holder}.
     * Another mod can redirect that call -- SuperChunk lists FULL chunks with
     * changes still to send, for a render distance past the simulation
     * distance -- and the walk on the pool runs whatever the call became, so a
     * serial walk has to ask the same thing.
     */
    private static LevelChunk tickingChunk(ChunkHolder holder) {
        Method redirect = REDIRECT.get();
        if (redirect == null) return holder.getTickingChunk();
        try {
            return (LevelChunk) redirect.invoke(OWNER.get(), holder);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("could not ask the redirected getTickingChunk", e);
        }
    }

    /** The chunk source whose tickChunks is running, for the redirect's receiver. */
    private static final ThreadLocal<ServerChunkCache> OWNER = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicReference<Method> REDIRECT = new java.util.concurrent.atomic.AtomicReference<>();
    private static volatile boolean redirectResolved;

    /** A mixin redirect of the call is merged into ServerChunkCache as {@code redirect$...(ChunkHolder)LevelChunk}. */
    public static void owner(ServerChunkCache source) {
        OWNER.set(source);
        if (!redirectResolved) {
            for (Method method : ServerChunkCache.class.getDeclaredMethods()) {
                if (method.getName().startsWith("redirect$") && method.getReturnType() == LevelChunk.class
                        && method.getParameterCount() == 1 && method.getParameterTypes()[0] == ChunkHolder.class) {
                    method.setAccessible(true);
                    REDIRECT.set(method);
                }
            }
            redirectResolved = true;
        }
    }

    /** After the broadcast: every holder in the loop's list has sent what it had. */
    public static void checkBroadcast(List<?> list) {
        for (Object entry : list) {
            check(!changes(((ChunkScan.Entry) entry).skein$holder()), "a holder with changes was not broadcast");
        }
        broadcasts++;
    }

    public static void beginSweep() {
        sweeping = true;
        OFFERED.clear();
        sweepSaves = 0;
        sweepScansAtStart = ChunkScan.saveScans();
    }

    public static void offered(ChunkHolder holder, boolean didSave) {
        if (!sweeping) return;
        OFFERED.add(holder);
        offered++;
        if (didSave) {
            sweepSaves++;
            saved++;
        }
    }

    /**
     * Every holder the sweep was not offered, through vanilla's own
     * {@code saveChunkIfNeeded}: it must answer false and leave the holder as
     * it was. Not after a sweep that stopped at its twentieth save, which
     * leaves the rest for the next tick in vanilla too, and not for a holder
     * whose cooldown runs out within a second of now, which could have run out
     * since the pool looked.
     */
    public static void endSweep(ChunkMap chunkMap) {
        sweeping = false;
        sweeps++;
        // A sweep Skein did not pick for: SuperChunk hands vanilla's an empty
        // map and saves chunks its own way.
        if (ChunkScan.saveScans() == sweepScansAtStart) return;
        if (sweepSaves >= 20) return;
        ChunkScan.Visible visible = (ChunkScan.Visible) chunkMap;
        ChunkHolder[] holders = visible.skein$visibleHolders();
        int count = visible.skein$visibleCount();
        ChunkMapInvoker invoker = (ChunkMapInvoker) chunkMap;
        long now = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            ChunkHolder holder = holders[i];
            if (OFFERED.contains(holder)) continue;
            net.minecraft.world.level.chunk.ChunkAccess chunk = holder.getLatestChunk();
            if (chunk != null) {
                long until = invoker.skeinTest$chunkSaveCooldowns().getOrDefault(chunk.getPos().toLong(), -1L);
                if (until > 0 && Math.abs(until - now) < 1000) continue;
            }
            boolean accessible = holder.wasAccessibleSinceLastSave();
            boolean unsaved = chunk != null && chunk.isUnsaved();
            check(!invoker.skeinTest$saveChunkIfNeeded(holder), "the save sweep skipped a holder that needed saving at "
                    + holder.getPos());
            check(holder.wasAccessibleSinceLastSave() == accessible && (chunk == null || chunk.isUnsaved() == unsaved),
                    "saveChunkIfNeeded changed a holder the save sweep skipped, at " + holder.getPos());
            skippedChecked++;
        }
        sweepsChecked++;
    }

    private static boolean changes(ChunkHolder holder) {
        ChunkScan.Changes changes = (ChunkScan.Changes) holder;
        return changes.skein$hasChangedSections() || !changes.skein$skyChangedLightSectionFilter().isEmpty()
                || !changes.skein$blockChangedLightSectionFilter().isEmpty();
    }

    static String verify() {
        active = false;
        ChunkScan.minHolders = previousMin;
        ChunkScan.minSaveHolders = previousSaveMin;
        long scans = ChunkScan.scans() - scansBefore;
        long saveScans = ChunkScan.saveScans() - saveScansBefore;
        check(walks >= 50 && broadcasts >= 50, "chunk walks checked " + walks + ", broadcasts " + broadcasts);
        check(scans >= 2L * walks, "only " + scans + " of " + walks + " ticks' walks ran on the pool");
        check(dirty >= walks, "only " + dirty + " holders had changes across " + walks + " walks");
        if (saveScans == 0 && sweeps > 0) {
            Skein.LOGGER.info("Chunk scan verification: the save sweep is another mod's ({} sweeps, none picked by "
                    + "Skein)", sweeps);
        } else {
            // The mods run's hoppers and furnaces keep so many chunks unsaved that
            // most sweeps stop at their twentieth save, and those are not checked.
            int least = Boolean.getBoolean("skein.test.mods") ? 20 : 50;
            check(sweepsChecked >= least && saveScans >= sweeps, "save sweeps checked " + sweepsChecked + " of " + sweeps
                    + ", " + saveScans + " picked on the pool");
            check(saved >= 1 && skippedChecked >= 1000L, "save sweeps saved " + saved + " chunks and checked "
                    + skippedChecked + " skipped holders");
        }
        LookupTickets.count = false;
        long repeats = LookupTickets.repeats() - repeatsBefore;
        long missing = LookupTickets.missing() - missingBefore;
        check(missing == 0, missing + " of " + repeats + " lookup tickets dropped as repeats were not in the chunk's set");
        check(repeats > 0, "no parked lookup ticket was dropped as a repeat");
        Skein.LOGGER.info("Lookup tickets: {} parked ones dropped as repeats, each already in its chunk's set", repeats);
        Skein.LOGGER.info("Chunk scan verification passed: {} ticks' walks ({} entries) matched a serial walk in order, "
                + "and {} broadcasts left no changes behind, {} holders with changes among them; {} save sweeps "
                + "offered {} holders and saved {} chunks, and vanilla's own check found nothing to do for any of the "
                + "{} holders they skipped", walks, entries, broadcasts, dirty, sweeps, offered, saved, skippedChecked);
        return walks + " chunk walks, " + sweeps + " save sweeps (" + saved + " saves, " + skippedChecked
                + " skipped holders re-checked), " + repeats + " repeated lookup tickets";
    }
}
