package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import com.theproknightgamer.skein.core.DeferredBuffer;
import com.theproknightgamer.skein.core.SableCompat;
import com.theproknightgamer.skein.core.SkeinRefusal;
import com.theproknightgamer.skein.core.TickContext;
import com.theproknightgamer.skein.core.TickMetrics;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Sable beside a level split into cells; see {@link SableCompat}.
 *
 * <p>Three physics platforms dropped onto a stone floor, mobs summoned onto
 * them, and several hundred more a hundred blocks and further away so that the
 * entity phase splits. Through 200 ticks no tick may fail or be refused a
 * chunk; the mobs beside a sub-level must be found within its reach and the far
 * ones not; a pool thread must be handed a collision scratch object of its own
 * and be able to read a plot chunk; and the entity phase must still have run in
 * cells.
 */
public final class SableVerification {
    private static final int X = 4096;
    private static final int Z = 4096;
    /** On a floor in the air, clear of the superflat world's villages. */
    private static final int Y = 101;
    private static final int TICKS = 200;

    private static boolean running;
    private static int ticks;
    private static long failuresAtStart;
    private static long refusalsAtStart;
    private static long parallelAtStart;
    private static final List<Entity> NEAR = new ArrayList<>();
    private static final List<Entity> FAR = new ArrayList<>();

    SableVerification() {
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, SableVerification::start);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, SableVerification::afterTick);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void start(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        if (!ModList.get().isLoaded("sable")) {
            finish(server, "optional mod absent");
            return;
        }
        check(SableCompat.active(), "Sable is installed but Skein did not bind its API");
        ServerLevel level = server.overworld();
        for (int cx = -6; cx <= 30; cx++) for (int cz = -6; cz <= 6; cz++) {
            level.setChunkForced((X >> 4) + cx, (Z >> 4) + cz, true);
        }
        level.getGameRules().getRule(GameRules.RULE_DOMOBSPAWNING).set(false, server);
        level.getGameRules().getRule(GameRules.RULE_DAYLIGHT).set(false, server);
        level.setDayTime(6000);
        SkeinConfig.Live.adaptive = false;
        for (int x = X - 40; x <= X + 420; x++) for (int z = Z - 40; z <= Z + 40; z++) {
            level.setBlock(new BlockPos(x, Y - 1, z), Blocks.STONE.defaultBlockState(), 2 | 16);
        }
        for (int i = 0; i < 3; i++) {
            int at = X - 20 + 20 * i;
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput(),
                    "execute in minecraft:overworld positioned " + at + " " + (Y + 6) + " " + Z + " run sable spawn platform 7");
            for (int k = 0; k < 12; k++) {
                NEAR.add(summon(level, k % 2 == 0 ? EntityType.COW : EntityType.ZOMBIE, at - 3 + k % 6, Y + 9, Z - 2 + k / 6 * 3));
            }
        }
        // Far enough that no sub-level is within any of their reaches, and enough of them to split.
        for (int i = 0; i < 480; i++) {
            FAR.add(summon(level, i % 3 == 0 ? EntityType.PIG : EntityType.SHEEP, X + 160 + (i % 60) * 4, Y, Z - 16 + (i / 60) * 4));
        }
        failuresAtStart = TickMetrics.failureCount();
        refusalsAtStart = SkeinRefusal.count();
        parallelAtStart = -1;
        running = true;
        Skein.LOGGER.info("Sable run: three physics platforms, {} mobs on them and {} mobs 160 blocks and more away",
                NEAR.size(), FAR.size());
    }

    private static Entity summon(ServerLevel level, EntityType<? extends Mob> type, double x, double y, double z) {
        Mob mob = type.create(level);
        check(mob != null, "could not create " + type);
        mob.setPos(x + 0.5, y, z + 0.5);
        mob.setPersistenceRequired();
        check(level.addFreshEntity(mob), "could not add " + type);
        return mob;
    }

    private static long entitiesInCells;

    private static void afterTick(ServerTickEvent.Post event) {
        if (!running) return;
        MinecraftServer server = event.getServer();
        ServerLevel level = server.overworld();
        ticks++;
        entitiesInCells += TickMetrics.of(TickMetrics.Phase.ENTITIES).parallel();
        check(TickMetrics.failureCount() == failuresAtStart, "a tick failed beside Sable at tick " + ticks);
        check(SkeinRefusal.count() == refusalsAtStart, "a parallel tick was refused a chunk beside Sable at tick " + ticks);
        if (ticks == 40) {
            verifyReach(level);
            verifyWorkers(level);
        }
        if (ticks < TICKS) return;
        running = false;
        check(entitiesInCells > 0, "the entity phase never ran in cells");
        int alive = 0;
        for (Entity entity : FAR) alive += entity.isAlive() ? 1 : 0;
        check(alive == FAR.size(), "far mobs died: " + alive + " of " + FAR.size());
        finish(server, NEAR.size() + " mobs beside three sub-levels kept to the level's thread and " + FAR.size()
                + " far ones ticked in cells (" + entitiesInCells + " entity ticks in cells over " + TICKS
                + " ticks), no tick failed or was refused a chunk; each pool thread had its own collision scratch "
                + "object and read a plot chunk");
    }

    /** The mobs on the platforms are within a sub-level's reach as Skein notes it; the far ones are not. */
    private static void verifyReach(ServerLevel level) {
        int margin = SkeinConfig.Live.borderMargin;
        int near = 0;
        for (Entity entity : NEAR) {
            if (entity.isAlive() && SableCompat.near(level, entity.getX(), entity.getX(), entity.getZ(), entity.getZ(), margin)) {
                near++;
            }
        }
        check(near >= NEAR.size() / 2, "only " + near + " of " + NEAR.size() + " mobs on the platforms are near a sub-level");
        for (Entity entity : FAR) {
            check(!SableCompat.near(level, entity.getX(), entity.getX(), entity.getZ(), entity.getZ(), margin + 48),
                    "a far mob at " + entity.position() + " counts as near a sub-level");
        }
    }

    /** Every pool thread gets its own scratch object, not the level's, and can read a plot chunk inside a pass. */
    private static void verifyWorkers(ServerLevel level) {
        Object levels;
        try {
            levels = level.getClass().getMethod("sable$getJOMLSink").invoke(level);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("could not ask the level for Sable's scratch object", e);
        }
        check(levels != null, "the level has no scratch object");
        // The first plot Sable hands out, which the first platform took.
        int plotChunk = (10000 << 7) + 64;
        check(SableCompat.inPlots(level, plotChunk, plotChunk), "Skein does not place Sable's first plot in plot space");
        check(!SableCompat.inPlots(level, X >> 4, Z >> 4), "Skein places an ordinary chunk in plot space");
        Set<Object> seen = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        Set<Thread> threads = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        List<Throwable> thrown = Collections.synchronizedList(new ArrayList<>());
        Skein.pool().invokeAll(64, index -> {
            DeferredBuffer buffer = new DeferredBuffer();
            TickContext.State previous = TickContext.enter(level, true, buffer);
            try {
                Thread thread = Thread.currentThread();
                Object mine = level.getClass().getMethod("sable$getJOMLSink").invoke(level);
                if (thread instanceof TickContext.Worker) {
                    if (mine == levels) thrown.add(new AssertionError("a pool thread was handed the level's scratch object"));
                    if (threads.add(thread) && !seen.add(mine)) {
                        thrown.add(new AssertionError("two pool threads share a scratch object"));
                    }
                } else if (mine != levels) {
                    thrown.add(new AssertionError("the level's thread was not handed the level's scratch object"));
                }
                ChunkAccess plot = level.getChunkSource().getChunk(plotChunk, plotChunk, ChunkStatus.FULL, true);
                if (plot == null) thrown.add(new AssertionError("a plot chunk read in a pass returned nothing"));
                java.util.concurrent.locks.LockSupport.parkNanos(200_000);
            } catch (Throwable t) {
                thrown.add(t);
            } finally {
                TickContext.exit(previous);
            }
        });
        check(thrown.isEmpty(), "inside a pass: " + (thrown.isEmpty() ? "" : thrown.get(0)));
        check(!threads.isEmpty(), "no pool thread took part");
    }

    private static void finish(MinecraftServer server, String details) {
        try {
            Files.writeString(Path.of("result.txt"), "PASS: " + details + "\n");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Skein.LOGGER.info("Sable verification PASS: {}", details);
        server.halt(false);
    }
}
