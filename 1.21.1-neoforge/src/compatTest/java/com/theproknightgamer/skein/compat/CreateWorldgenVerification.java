package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.CreateCompat;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStartedEvent;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * World generation beside Create's lock ({@code -PcreateWorldgenTest}, with
 * Create among {@code -PextraTestModsDir}).
 *
 * <p>A rotation walk holds {@link CreateCompat#LOCK} from start to finish and
 * reads the block beside each member, which loads -- generating it if need be
 * -- a chunk that is not loaded yet. Generation runs on threads of its own,
 * and placing a structure loads its block entities there: a redstone link's
 * looks up its frequencies as it loads. This holds the lock on the server
 * thread, as the walk does, and asks for chunks nobody has generated, each
 * with the test mod's {@code create_links} structure in it (every chunk of a
 * flat void-biome world). While the frequencies were under the same lock, the
 * first such chunk never finished.
 */
public final class CreateWorldgenVerification {
    private static final int CHUNKS = 8;
    /** Under the server watchdog's 60 seconds, so this one gets to dump the threads. */
    private static final long TIMEOUT_SECONDS = 45;

    private static volatile Thread holder;
    private static final AtomicInteger offThread = new AtomicInteger();
    private static final Set<String> threads = ConcurrentHashMap.newKeySet();

    CreateWorldgenVerification() {
        NeoForge.EVENT_BUS.addListener(ServerStartedEvent.class, CreateWorldgenVerification::start);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** From {@code CreateFrequencyProbeMixin}, at the head of every frequency lookup. */
    public static void frequencyLookup() {
        Thread current = Thread.currentThread();
        Thread holding = holder;
        if (holding != null && current != holding) {
            offThread.incrementAndGet();
            threads.add(current.getName().replaceAll("\\d+$", "N"));
        }
    }

    private static void start(ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        ServerLevel level = server.overworld();
        check(ModList.get().isLoaded("create"), "Create is not installed");
        CountDownLatch done = new CountDownLatch(1);
        Thread watchdog = new Thread(() -> watch(done), "skein-test-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        int links = 0;
        for (int i = 0; i < CHUNKS; i++) {
            // Far apart, so each is generated from nothing while the lock is held.
            int x = 4000 + i * 8;
            int z = 4000;
            check(level.getChunkSource().getChunkNow(x, z) == null, "test chunk " + x + "," + z + " already loaded");
            LevelChunk chunk;
            holder = Thread.currentThread();
            try {
                synchronized (CreateCompat.LOCK) {
                    chunk = level.getChunk(x, z);
                }
            } finally {
                holder = null;
            }
            int here = 0;
            for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
                if ("create:redstone_link".equals(String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType())))) {
                    here++;
                }
            }
            check(here > 0, "no redstone link was generated in chunk " + x + "," + z);
            links += here;
        }
        done.countDown();
        check(offThread.get() > 0, "no frequency was looked up off the server thread while it held the lock");

        String details = CHUNKS + " chunks generated while the server thread held Create's lock, " + links
                + " redstone links placed in them; " + offThread.get() + " frequency lookups made meanwhile on "
                + new TreeSet<>(threads);
        try {
            Files.writeString(Path.of("result.txt"), "PASS: " + details + "\n");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Skein.LOGGER.info("Create world generation verification PASS: {}", details);
        server.halt(false);
    }

    private static void watch(CountDownLatch done) {
        try {
            if (done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) return;
        } catch (InterruptedException e) {
            return;
        }
        StringBuilder dump = new StringBuilder();
        for (ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            dump.append(info);
        }
        String failure = "FAIL: a chunk generated while the server thread held Create's lock did not finish in "
                + TIMEOUT_SECONDS + " s";
        Skein.LOGGER.error("{}\n{}", failure, dump);
        try {
            Files.writeString(Path.of("result.txt"), failure + "\n\n" + dump);
        } catch (Exception ignored) {
            // Halting anyway; the log has the dump.
        }
        Runtime.getRuntime().halt(1);
    }
}
