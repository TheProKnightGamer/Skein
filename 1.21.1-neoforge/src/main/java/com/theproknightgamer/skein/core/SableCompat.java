package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * Sable moves block structures with physics: a ship, a door on a hinge, a
 * falling tower. Each one, a sub-level, keeps its blocks in a plot of chunks
 * twenty million blocks out and is drawn, collided with and interacted with
 * where its pose puts it in the world. Three things about that do not fit a
 * level split into cells.
 *
 * <p><b>Plot chunks are not in the chunk map's published view at the status a
 * lookup asks for.</b> Sable answers for them itself, at the head of
 * {@code ServerChunkCache.getChunkFutureMainThread}, with the plot's chunk or
 * an empty one and never a load. A worker's lookup never got that far: it found
 * nothing published and refused, as it must for a chunk that would have to be
 * loaded, and a mob beside a ship lost its tick. Those lookups now go to
 * Sable's answer ({@link #inPlots}).
 *
 * <p><b>Sable's code is written for one thread a level.</b> Every entity move
 * runs its collision against sub-levels through a scratch object the level
 * owns ({@code LevelReusedVectors}): the entity's bounds, the motion, a dozen
 * temporaries, written before it is known whether any sub-level is near. Two
 * cells moving entities at once tore each other's bounds, and a mob far from
 * any ship was collided with one ("Enormous local sub-level collision bounds"
 * in the log). Each worker gets a scratch object of its own
 * ({@link #ownScratch}); it carries nothing from one call to the next.
 *
 * <p><b>What a sub-level is touched by is not where its blocks are.</b> A
 * hopper on a ship is filed by its plot position and takes items from the world
 * around the ship; a mob on deck reads and writes the plot. Sable's own
 * bookkeeping for all of that -- the physics engine behind a native call, the
 * plot's bounds, static temporaries -- is single-threaded too. So whatever
 * could reach a sub-level stays on the level's thread, where Sable expects it:
 * an entity within its reach of a sub-level's bounds, a block entity, scheduled
 * tick or random-ticked chunk within a margin of them, and anything standing in
 * plot space ({@link #near}, {@link #pinsBlock}). Everything else in the level
 * is further from every sub-level than a tick reaches, and runs in cells as
 * before.
 *
 * <p>Sable is read through method handles on its public API, bound once. If
 * they cannot be bound -- another version of Sable -- Skein says so and behaves
 * as it did without this class.
 */
public final class SableCompat {
    private SableCompat() {}

    /** Sable's API, bound without loading anything else of it. */
    private static final class Api {
        static final MethodHandle CONTAINER;
        static final MethodHandle IN_BOUNDS;
        static final MethodHandle SUB_LEVELS;
        static final MethodHandle BOUNDS;
        static final MethodHandle REMOVED;
        static final MethodHandle[] EDGES;
        static final MethodHandle NEW_SCRATCH;
        static final Throwable FAILURE;

        static {
            MethodHandle container = null, inBounds = null, subLevels = null, bounds = null, removed = null,
                    newScratch = null;
            MethodHandle[] edges = null;
            Throwable failure = null;
            try {
                ClassLoader loader = SableCompat.class.getClassLoader();
                // Found by exact signature: asking the class for all its methods
                // would load the client level one of them takes.
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                Class<?> containerType = Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer", false, loader);
                Class<?> subLevelType = Class.forName("dev.ryanhcode.sable.sublevel.SubLevel", false, loader);
                Class<?> boxType = Class.forName("dev.ryanhcode.sable.companion.math.BoundingBox3dc", false, loader);
                Class<?> scratchType = Class.forName("dev.ryanhcode.sable.api.math.LevelReusedVectors", false, loader);
                container = lookup.findStatic(containerType, "getContainer", MethodType.methodType(containerType, Level.class))
                        .asType(MethodType.methodType(Object.class, Level.class));
                inBounds = lookup.findVirtual(containerType, "inBounds",
                                MethodType.methodType(boolean.class, int.class, int.class))
                        .asType(MethodType.methodType(boolean.class, Object.class, int.class, int.class));
                subLevels = lookup.findVirtual(containerType, "getAllSubLevels", MethodType.methodType(List.class))
                        .asType(MethodType.methodType(List.class, Object.class));
                bounds = lookup.findVirtual(subLevelType, "boundingBox", MethodType.methodType(boxType))
                        .asType(MethodType.methodType(Object.class, Object.class));
                removed = lookup.findVirtual(subLevelType, "isRemoved", MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
                String[] names = { "minX", "maxX", "minZ", "maxZ" };
                edges = new MethodHandle[names.length];
                for (int i = 0; i < names.length; i++) {
                    edges[i] = lookup.findVirtual(boxType, names[i], MethodType.methodType(double.class))
                            .asType(MethodType.methodType(double.class, Object.class));
                }
                newScratch = lookup.findConstructor(scratchType, MethodType.methodType(void.class))
                        .asType(MethodType.methodType(Object.class));
            } catch (Throwable unbound) {
                failure = unbound;
            }
            CONTAINER = container;
            IN_BOUNDS = inBounds;
            SUB_LEVELS = subLevels;
            BOUNDS = bounds;
            REMOVED = removed;
            EDGES = edges;
            NEW_SCRATCH = newScratch;
            FAILURE = failure;
        }
    }

    private static final boolean ACTIVE = bind();

    private static boolean bind() {
        boolean installed;
        try {
            net.neoforged.fml.ModList mods = net.neoforged.fml.ModList.get();
            installed = mods != null && mods.isLoaded("sable");
        } catch (Throwable notAvailable) {
            installed = false;
        }
        if (!installed) {
            return false;
        }
        if (Api.FAILURE != null) {
            Skein.LOGGER.warn("Skein: Sable is installed but its sub-levels could not be read ({}). Entities and "
                    + "machines beside a sub-level are not kept on the level's thread; expect \"refused to load "
                    + "chunk\" warnings near them, or set entities.enabled and blockEntities.enabled to false.",
                    Api.FAILURE.toString());
            return false;
        }
        Skein.LOGGER.info("Skein: Sable found; whatever can reach a sub-level ticks on its level's thread, "
                + "plot chunks are read through Sable, and each worker has its own collision scratch object");
        return true;
    }

    /** Whether Sable is installed and readable. */
    public static boolean active() {
        return ACTIVE;
    }

    /** Further than this past the margin nothing files in a cell anyway; see {@code EntityTicker}. */
    private static final double FARTHEST_REACH = 256.0;
    /** A sub-level's bounds are where it is now; its last tick's are swept against too. */
    private static final double PAD = 4.0;

    /**
     * One level's sub-levels as last noted: the plot space's chunk bounds,
     * which never change, and each sub-level's box in the world, four values
     * each ({@code minX, maxX, minZ, maxZ}), with the box around all of them.
     */
    private record Noted(Level level, Object container, double[] boxes, int count,
                         double minX, double maxX, double minZ, double maxZ) {}

    private static final Noted[] NONE = new Noted[0];
    /** Replaced whole by the level's own thread; read by its workers. */
    private static volatile Noted[] noted = NONE;

    private static Noted of(Level level) {
        for (Noted entry : noted) {
            if (entry.level == level) {
                return entry;
            }
        }
        return null;
    }

    private static synchronized void publish(Noted fresh) {
        Noted[] before = noted;
        int kept = 0;
        Noted[] after = new Noted[before.length + 1];
        for (Noted entry : before) {
            // Levels of a server that has stopped go with the first tick of the next.
            if (entry.level != fresh.level && entry.level.getServer() == fresh.level.getServer()) {
                after[kept++] = entry;
            }
        }
        after[kept++] = fresh;
        noted = kept == after.length ? after : java.util.Arrays.copyOf(after, kept);
    }

    /**
     * Notes where every sub-level of {@code level} is, for the phase about to
     * file its work. On the level's thread, with nothing of the level running:
     * sub-levels move when Sable steps its physics at the head of the level's
     * tick, before any phase.
     */
    public static void begin(ServerLevel level) {
        if (!ACTIVE) {
            return;
        }
        try {
            Object container = (Object) Api.CONTAINER.invokeExact((Level) level);
            if (container == null) {
                publish(new Noted(level, null, new double[0], 0, 0, 0, 0, 0));
                return;
            }
            List<?> subLevels = (List<?>) Api.SUB_LEVELS.invokeExact(container);
            Noted before = of(level);
            double[] boxes = before != null && before.boxes.length >= 4 * subLevels.size()
                    ? before.boxes : new double[4 * Math.max(8, subLevels.size())];
            int count = 0;
            double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
            for (int i = 0; i < subLevels.size(); i++) {
                Object subLevel = subLevels.get(i);
                if ((boolean) Api.REMOVED.invokeExact(subLevel)) {
                    continue;
                }
                Object box = (Object) Api.BOUNDS.invokeExact(subLevel);
                double x0 = (double) Api.EDGES[0].invokeExact(box), x1 = (double) Api.EDGES[1].invokeExact(box);
                double z0 = (double) Api.EDGES[2].invokeExact(box), z1 = (double) Api.EDGES[3].invokeExact(box);
                if (!(x1 > x0) || !(z1 > z0)) {
                    // No blocks yet, or bounds that are not numbers: nothing to be near.
                    continue;
                }
                int at = 4 * count++;
                boxes[at] = x0 - PAD;
                boxes[at + 1] = x1 + PAD;
                boxes[at + 2] = z0 - PAD;
                boxes[at + 3] = z1 + PAD;
                minX = Math.min(minX, boxes[at]);
                maxX = Math.max(maxX, boxes[at + 1]);
                minZ = Math.min(minZ, boxes[at + 2]);
                maxZ = Math.max(maxZ, boxes[at + 3]);
            }
            // A new array's contents are published by the volatile write; a reused one is
            // only ever rewritten here, between phases, when no worker is reading it.
            publish(new Noted(level, container, boxes, count, minX, maxX, minZ, maxZ));
        } catch (Throwable unreadable) {
            failed(unreadable);
        }
    }

    private static volatile boolean warned;

    private static void failed(Throwable unreadable) {
        if (!warned) {
            warned = true;
            Skein.LOGGER.error("Skein: reading Sable's sub-levels failed; work near them is no longer kept on the "
                    + "level's thread", unreadable);
        }
    }

    /**
     * Whether chunk {@code (chunkX, chunkZ)} lies in Sable's plot space, where
     * Sable and not the chunk map answers for chunks.
     */
    public static boolean inPlots(Level level, int chunkX, int chunkZ) {
        if (!ACTIVE) {
            return false;
        }
        try {
            Noted entry = of(level);
            Object container = entry != null ? entry.container : (Object) Api.CONTAINER.invokeExact(level);
            return container != null && (boolean) Api.IN_BOUNDS.invokeExact(container, chunkX, chunkZ);
        } catch (Throwable unreadable) {
            failed(unreadable);
            return false;
        }
    }

    /** Whether any sub-level of {@code level} could be within {@link #FARTHEST_REACH} of {@code (x, z)}. */
    public static boolean anywhereNear(Level level, double x, double z) {
        Noted entry = ACTIVE ? of(level) : null;
        return entry != null && entry.count > 0
                && x >= entry.minX - FARTHEST_REACH && x <= entry.maxX + FARTHEST_REACH
                && z >= entry.minZ - FARTHEST_REACH && z <= entry.maxZ + FARTHEST_REACH;
    }

    /**
     * Whether a sub-level of {@code level}, as last noted ({@link #begin}), is
     * within {@code reach} blocks of the span {@code [minX, maxX] x [minZ, maxZ]}.
     * Heights are not compared: a cell is a column.
     */
    public static boolean near(Level level, double minX, double maxX, double minZ, double maxZ, double reach) {
        Noted entry = ACTIVE ? of(level) : null;
        if (entry == null || entry.count == 0
                || maxX + reach < entry.minX || minX - reach > entry.maxX
                || maxZ + reach < entry.minZ || minZ - reach > entry.maxZ) {
            return false;
        }
        double[] boxes = entry.boxes;
        for (int at = 0, end = 4 * entry.count; at < end; at += 4) {
            if (maxX + reach >= boxes[at] && minX - reach <= boxes[at + 1]
                    && maxZ + reach >= boxes[at + 2] && minZ - reach <= boxes[at + 3]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether a block at {@code pos} whose tick reaches {@code reach} blocks
     * has to tick on the level's thread: it is in plot space, or a sub-level is
     * within its reach.
     */
    public static boolean pinsBlock(Level level, BlockPos pos, int reach) {
        return ACTIVE && (near(level, pos.getX(), pos.getX() + 1.0, pos.getZ(), pos.getZ() + 1.0, reach)
                || inPlots(level, pos.getX() >> 4, pos.getZ() >> 4));
    }

    /**
     * This thread's own scratch object for Sable's collision code, or null on
     * a thread that is not one of the pool's, which keeps the level's.
     */
    public static Object ownScratch() {
        if (!(Thread.currentThread() instanceof TickContext.Worker worker)) {
            return null;
        }
        Object scratch = worker.local.sableScratch;
        if (scratch == null && ACTIVE) {
            try {
                scratch = (Object) Api.NEW_SCRATCH.invokeExact();
                worker.local.sableScratch = scratch;
            } catch (Throwable unreadable) {
                failed(unreadable);
            }
        }
        return scratch;
    }
}
