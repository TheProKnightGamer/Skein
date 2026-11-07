package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.SkeinConfig;
import com.theproknightgamer.skein.core.Demotions;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.SkeinCompat;
import com.theproknightgamer.skein.core.TickMetrics;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Skein beside other mods ({@code -PmodsTest}, with them in
 * {@code -PextraTestModsDir}): above all the optimisation mods, which rewrite
 * the methods Skein hooks and keep caches of their own.
 *
 * <p>Every hook has to have landed, or been left to the other mod on purpose,
 * and every in-level phase has to run in parallel over fixtures that reach
 * what such mods change: {@code SuperChunkVerification}'s hoppers, leaves and
 * scheduled updates in three dimensions and the moving items of the stress
 * run, plus furnaces smelting in every cell (recipe lookups and caches), mobs
 * in pens (goals, paths, points of interest, sheep eating grass), experience
 * orbs that merge, and lattices of dropped items a little further apart than
 * an item's cluster reach -- inside the box of a mod that widens it, which
 * is where two threads merging into one item would show as items gained or
 * lost.
 *
 * <p>With a mod installed that threads the same work its own way, the check is
 * instead that Skein stood down entirely and the server ticks on.
 */
final class ModsVerification {
    private static final String TAG = "skein_mods_fixture";
    private static final int CELLS = 4;
    private static final int FURNACES = 16;
    private static final int LATTICE = 8;
    /**
     * Further apart than a still item's cluster reach (two blocks, plus the
     * tenth every reach carries) and inside the box Get It Together, Drops!
     * merges in at its default, two blocks plus the other item's width.
     */
    private static final double SPACING = 2.2;
    private static final Item[] INPUTS = {Items.RAW_IRON, Items.RAW_GOLD, Items.SAND, Items.COBBLESTONE,
            Items.BEEF, Items.OAK_LOG, Items.KELP, Items.CACTUS};
    private static final EntityType<?>[] PEN = {EntityType.COW, EntityType.COW, EntityType.SHEEP, EntityType.SHEEP,
            EntityType.SHEEP, EntityType.PIG, EntityType.CHICKEN, EntityType.VILLAGER};

    private record Position(ServerLevel level, BlockPos pos) {}
    private static final List<Position> furnaces = new ArrayList<>();
    private static final List<Mob> mobs = new ArrayList<>();
    private static long latticeItems;
    private static int standingTicks;

    private ModsVerification() {}

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    /** The other mods' ids, for the result. */
    private static String others() {
        TreeSet<String> ids = new TreeSet<>();
        ModList.get().getMods().forEach(mod -> ids.add(mod.getModId()));
        ids.removeAll(List.of("minecraft", "neoforge", "skein", "skein_speedee_test"));
        return ids.toString();
    }

    /**
     * True when a mod Skein makes way for is installed: then Skein has to be
     * off from end to end, and the server is left to tick a while before the
     * run passes.
     */
    static boolean standingDown(MinecraftServer server) {
        String rival = SkeinCompat.rival();
        if (rival == null) {
            return false;
        }
        check(!SkeinConfig.Live.enabled && !SkeinConfig.Live.dimensions && !SkeinConfig.Live.entities
                && !SkeinConfig.Live.randomTicks && !SkeinConfig.Live.blockEntities && !SkeinConfig.Live.scheduledTicks
                && !SkeinConfig.Live.spawning && !SkeinConfig.Live.collisionIndex
                && !SkeinConfig.Live.threadedProjectileQueries && !SkeinConfig.Live.parallelPistonPushes
                && !SkeinConfig.Live.parallelExplosionRays && !SkeinConfig.Live.threadedEntityTracking,
                "a feature is still on beside " + rival);
        NeoForge.EVENT_BUS.addListener(ServerTickEvent.Post.class, event -> {
            if (++standingTicks == 200) {
                long parallel = 0;
                for (TickMetrics.Phase phase : TickMetrics.Phase.values()) parallel += TickMetrics.of(phase).parallel();
                check(parallel == 0, "Skein ran a phase in parallel while standing down");
                SpeedeeVerification.finish(event.getServer(), "stood down beside " + others() + " and ticked 200 "
                        + "ticks with every feature off: " + rival);
            }
        });
        Skein.LOGGER.info("Mods verification: Skein stands down: {}", rival);
        return true;
    }

    static void start(MinecraftServer server) {
        check(Hooks.blocked().isEmpty(), "features switched off by missing hooks: " + Hooks.summary());
        ServerLevel level = server.overworld();
        Field progress;
        try {
            progress = AbstractFurnaceBlockEntity.class.getDeclaredField("cookingProgress");
            progress.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        int margin = SkeinConfig.Live.loadedMarginChunks;
        for (int cell = 0; cell < CELLS; cell++) {
            // SuperChunkVerification's cells: chunks (origin >> 4) + 2..5, z 2..3.
            int origin = 2048 + cell * 256;
            for (int cx = (origin >> 4) + 2 - margin; cx <= (origin >> 4) + 5 + margin; cx++) {
                for (int cz = 2 - margin; cz <= 3 + margin; cz++) {
                    level.getChunk(cx, cz);
                    level.setChunkForced(cx, cz, true);
                }
            }
            for (int i = 0; i < FURNACES; i++) {
                BlockPos pos = new BlockPos(origin + 40 + (i % 8) * 3, 160, 40 + (i / 8) * 3);
                level.setBlock(pos, Blocks.FURNACE.defaultBlockState(), 3);
                AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) level.getBlockEntity(pos);
                furnace.setItem(0, new ItemStack(INPUTS[(i + cell) % INPUTS.length], 64));
                furnace.setItem(1, new ItemStack(Items.COAL, 64));
                try {
                    // Ten ticks from the first result, so every furnace finishes one inside the run.
                    progress.setInt(furnace, 190);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
                furnaces.add(new Position(level, pos));
            }
            for (int lattice = 0; lattice < 2; lattice++) {
                double x0 = origin + 40 + lattice * 24 + 0.5;
                for (int i = 0; i < LATTICE * LATTICE; i++) {
                    ItemEntity item = new ItemEntity(level, x0 + (i % LATTICE) * SPACING, 120,
                            40.5 + (i / LATTICE) * SPACING, new ItemStack(Items.OAK_PLANKS), 0, 0, 0);
                    item.setNoGravity(true);
                    item.addTag(TAG);
                    // Each lattice merges at a different point of the run, both schedulers included.
                    item.tickCount = (cell * 2 + lattice) * 5;
                    // A mod that merges items as they join (Staaaaaaaaaaaack) folds this one
                    // into a neighbour and refuses it, so the count is of items dropped.
                    level.addFreshEntity(item);
                    latticeItems++;
                }
            }
            int x1 = origin + 64, z1 = 34, x2 = origin + 79, z2 = 49;
            for (int x = x1; x <= x2; x++) {
                for (int y = -60; y <= -59; y++) {
                    level.setBlock(new BlockPos(x, y, z1), Blocks.GLASS.defaultBlockState(), 3);
                    level.setBlock(new BlockPos(x, y, z2), Blocks.GLASS.defaultBlockState(), 3);
                }
            }
            for (int z = z1; z <= z2; z++) {
                for (int y = -60; y <= -59; y++) {
                    level.setBlock(new BlockPos(x1, y, z), Blocks.GLASS.defaultBlockState(), 3);
                    level.setBlock(new BlockPos(x2, y, z), Blocks.GLASS.defaultBlockState(), 3);
                }
            }
            for (int i = 0; i < PEN.length * 2; i++) {
                Entity entity = PEN[i % PEN.length].create(level);
                check(entity instanceof Mob, "pen mob not created");
                Mob mob = (Mob) entity;
                mob.setPos(x1 + 2 + (i * 5) % 12 + 0.5, -60, z1 + 2 + (i * 7) % 12 + 0.5);
                mob.setPersistenceRequired();
                mob.addTag(TAG);
                check(level.addFreshEntity(mob), "pen mob rejected");
                mobs.add(mob);
            }
            for (int i = 0; i < 32; i++) {
                ExperienceOrb orb = new ExperienceOrb(level, x1 + 4 + (i % 4) * 0.4, -59.5, z1 + 4 + (i / 4) * 0.4, 1 + i % 5);
                orb.addTag(TAG);
                level.addFreshEntity(orb);
            }
        }
        Skein.LOGGER.info("Mods verification fixtures ready beside {}: {} furnaces, {} lattice items, {} penned mobs; {}",
                others(), furnaces.size(), latticeItems, mobs.size(), Hooks.summary());
    }

    /** Items in a stack, with the extra count Staaaaaaaaaaaack keeps beside it. */
    private static long count(ItemEntity item) {
        long count = item.getItem().getCount();
        try {
            Method extra = Class.forName("me.frankv.staaaaaaaaaaaack.Stxck").getMethod("getExtraItemCount", ItemEntity.class);
            count += ((Number) extra.invoke(null, item)).longValue();
        } catch (ClassNotFoundException absent) {
            // Not installed.
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return count;
    }

    static String verify(MinecraftServer server) {
        check(Hooks.blocked().isEmpty(), "a hook went missing during the run: " + Hooks.summary());
        check(Demotions.describe().isEmpty(), "types were moved back to the main thread: " + Demotions.describe());
        int smelted = 0;
        for (Position p : furnaces) {
            AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) p.level.getBlockEntity(p.pos);
            check(furnace != null, "furnace disappeared at " + p.pos);
            int input = furnace.getItem(0).getCount();
            int output = furnace.getItem(2).getCount();
            check(input + output == 64, "furnace at " + p.pos + " holds " + input + " + " + output + ", not 64");
            check(output > 0, "furnace at " + p.pos + " smelted nothing");
            smelted += output;
        }
        long items = 0;
        int stacks = 0;
        for (Entity entity : server.overworld().getAllEntities()) {
            if (entity instanceof ItemEntity item && item.getTags().contains(TAG) && !item.isRemoved()) {
                items += count(item);
                stacks++;
            }
        }
        check(items == latticeItems, "lattice items: " + latticeItems + " dropped, " + items + " left in "
                + stacks + " stacks");
        int ticked = 0;
        for (Mob mob : mobs) {
            check(!mob.isRemoved(), "penned " + mob.getType() + " disappeared");
            if (mob.tickCount > 100) ticked++;
        }
        check(ticked == mobs.size(), "penned mobs stopped ticking: " + ticked + " of " + mobs.size());
        return "beside " + others() + ": " + Hooks.summary() + "; " + furnaces.size() + " furnaces conserved items ("
                + smelted + " smelted); " + latticeItems + " lattice items conserved, merged into " + stacks
                + " stacks; " + mobs.size() + " penned mobs ticked";
    }
}
