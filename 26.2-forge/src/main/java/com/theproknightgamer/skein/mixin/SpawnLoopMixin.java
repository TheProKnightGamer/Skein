package com.theproknightgamer.skein.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.DimensionTicker;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.NaturalSpawns;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Natural spawning's loop, with its read-only half on the pool; see
 * {@link NaturalSpawns}. And the walk that finds its chunks, with the lookups
 * on the pool as {@link ChunkLoopMixin} does for the random ticks' walk.
 *
 * <p>The loop's order is known once vanilla has shuffled its chunks, and its
 * caps and categories at the first chunk it spawns in, which is where the
 * plans are made. Each chunk's spawn is then replaced by its plan's commit at
 * the point in the loop where vanilla would have spawned there, so the
 * inhabited time and thunder around it stay vanilla's, in vanilla's order.
 *
 * <p>Below the default priority, as {@link ChunkLoopMixin} is: another mod's
 * wrapper of the spawn stays outside this one and decides first whether it
 * happens at all.
 */
@HookFor(Hooks.Feature.SPAWNING)
@Mixin(value = ServerChunkCache.class, priority = 900)
public abstract class SpawnLoopMixin {

    @Shadow @Final public ServerLevel level;

    @Unique private final NaturalSpawns.Loop skein$spawns = new NaturalSpawns.Loop();

    /** The walk's own answer, on the ticks it is compared with the pool's. */
    @Unique private final List<LevelChunk> skein$ownSpawnWalk = new ArrayList<>();
    @Unique private int skein$spawnWalks;
    /** Set for good once the two walks differ: another mod has changed which chunks spawning visits. */
    @Unique private boolean skein$spawnWalkDiffers;

    /**
     * The spawning chunks, looked up on the pool ({@link ChunkScan.TickingWalk}),
     * in the walk's order. Its first eight answers, and one a minute after that,
     * are compared with the walk's own, so a mod that changes which chunks it
     * visits keeps its walk.
     */
    @HookFor(Hooks.Feature.CHUNK_SCAN)
    @WrapOperation(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;J)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/server/level/ChunkMap;collectSpawningChunks(Ljava/util/List;)V"))
    private void skein$collectSpawningChunks(ChunkMap map, List<LevelChunk> out, Operation<Void> original) {
        if (this.skein$spawnWalkDiffers || !out.isEmpty() || !ChunkScan.eligible()
                || DimensionTicker.isQuarantined(this.level)
                || !((ChunkScan.TickingWalk) map).skein$scanSpawningChunks(out)) {
            original.call(map, out);
            return;
        }
        int walk = this.skein$spawnWalks++;
        if (walk < 8 || walk % 1200 == 0 || ChunkScan.compareEveryWalk) {
            List<LevelChunk> own = this.skein$ownSpawnWalk;
            try {
                original.call(map, own);
                boolean same = own.equals(out);
                ChunkScan.countComparison(same);
                if (!same) {
                    this.skein$spawnWalkDiffers = true;
                    out.clear();
                    out.addAll(own);
                    Skein.LOGGER.info("Skein: another mod changes which chunks {}'s natural spawning visits; that "
                            + "walk stays on the level's own thread.", this.level.dimension().identifier());
                }
            } finally {
                own.clear();
            }
        }
    }

    @WrapOperation(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;J)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/util/Util;shuffle(Ljava/util/List;Lnet/minecraft/util/RandomSource;)V"))
    private void skein$spawnOrder(List<?> chunks, RandomSource random, Operation<Void> original) {
        original.call(chunks, random);
        this.skein$spawns.begin(chunks);
    }

    @WrapOperation(method = "tickSpawningChunk",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/world/level/NaturalSpawner;spawnForChunk(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/NaturalSpawner$SpawnState;Ljava/util/List;)V"))
    private void skein$spawnFromPlan(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                     List<MobCategory> categories, Operation<Void> original) {
        if (!this.skein$spawns.spawn(level, chunk, state, categories)) {
            original.call(level, chunk, state, categories);
        }
    }

    @Inject(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;J)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V"))
    private void skein$spawnLoopEnds(ProfilerFiller profiler, long timeDiff, CallbackInfo ci) {
        this.skein$spawns.end(this.level);
    }
}
