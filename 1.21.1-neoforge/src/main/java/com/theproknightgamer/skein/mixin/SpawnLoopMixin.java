package com.theproknightgamer.skein.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.NaturalSpawns;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Natural spawning's loop, with its read-only half on the pool; see
 * {@link NaturalSpawns}.
 *
 * <p>The loop's order is known once vanilla has shuffled its chunks, and its
 * caps and category switches at the first chunk it spawns in, which is where
 * the plans are made. Each chunk's spawn is then replaced by its plan's commit
 * at the point in the loop where vanilla would have spawned there, so the
 * inhabited time around it stays vanilla's, in vanilla's order.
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

    @WrapOperation(method = "tickChunks",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/Util;shuffle(Ljava/util/List;Lnet/minecraft/util/RandomSource;)V"))
    private void skein$spawnOrder(List<?> chunks, RandomSource random, Operation<Void> original) {
        original.call(chunks, random);
        this.skein$spawns.begin(chunks);
    }

    @WrapOperation(method = "tickChunks",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/world/level/NaturalSpawner;spawnForChunk(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/LevelChunk;Lnet/minecraft/world/level/NaturalSpawner$SpawnState;ZZZ)V"))
    private void skein$spawnFromPlan(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                     boolean friendlies, boolean monsters, boolean persistent,
                                     Operation<Void> original) {
        if (!this.skein$spawns.spawn(level, chunk, state, friendlies, monsters, persistent)) {
            original.call(level, chunk, state, friendlies, monsters, persistent);
        }
    }

    @Inject(method = "tickChunks",
            at = @At(value = "INVOKE", target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V"))
    private void skein$spawnLoopEnds(CallbackInfo ci) {
        this.skein$spawns.end(this.level);
    }
}
