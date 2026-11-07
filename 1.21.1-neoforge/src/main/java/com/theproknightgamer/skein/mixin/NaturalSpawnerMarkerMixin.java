package com.theproknightgamer.skein.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Markers that do nothing, around the bodies of the four methods whose loops
 * {@link com.theproknightgamer.skein.core.NaturalSpawns} runs itself: the
 * census of {@code createState}, the category loop of {@code spawnForChunk},
 * the start position of {@code spawnCategoryForChunk} and the position loop of
 * {@code spawnCategoryForPosition}. The steps inside those loops are vanilla's
 * own, called one by one; the loops are not. If another mod injects between
 * these markers or overwrites one of the methods, the hook audit switches
 * parallel spawning off and spawning runs as that mod made it. Applied last,
 * so the opening marker is the first thing in each method.
 */
@Mixin(value = NaturalSpawner.class, priority = 10000)
public abstract class NaturalSpawnerMarkerMixin {

    @HookFor(value = Hooks.Feature.SPAWNING, yieldsUntil = "skein$createStateEnd")
    @Inject(method = "createState", at = @At("HEAD"))
    private static void skein$createStateStart(int spawnableChunks, Iterable<Entity> entities,
                                               NaturalSpawner.ChunkGetter chunks, LocalMobCapCalculator caps,
                                               CallbackInfoReturnable<NaturalSpawner.SpawnState> cir) {
    }

    @HookFor({})
    @ModifyReturnValue(method = "createState", at = @At("RETURN"))
    private static NaturalSpawner.SpawnState skein$createStateEnd(NaturalSpawner.SpawnState state) {
        return state;
    }

    @HookFor(value = Hooks.Feature.SPAWNING, yieldsUntil = "skein$spawnForChunkEnd")
    @Inject(method = "spawnForChunk", at = @At("HEAD"))
    private static void skein$spawnForChunkStart(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                                 boolean friendlies, boolean monsters, boolean persistent,
                                                 CallbackInfo ci) {
    }

    @HookFor({})
    @Inject(method = "spawnForChunk", at = @At("TAIL"))
    private static void skein$spawnForChunkEnd(ServerLevel level, LevelChunk chunk, NaturalSpawner.SpawnState state,
                                               boolean friendlies, boolean monsters, boolean persistent,
                                               CallbackInfo ci) {
    }

    @HookFor(value = Hooks.Feature.SPAWNING, yieldsUntil = "skein$spawnCategoryForChunkEnd")
    @Inject(method = "spawnCategoryForChunk", at = @At("HEAD"))
    private static void skein$spawnCategoryForChunkStart(MobCategory category, ServerLevel level, LevelChunk chunk,
                                                         NaturalSpawner.SpawnPredicate extraTest,
                                                         NaturalSpawner.AfterSpawnCallback callback, CallbackInfo ci) {
    }

    @HookFor({})
    @Inject(method = "spawnCategoryForChunk", at = @At("TAIL"))
    private static void skein$spawnCategoryForChunkEnd(MobCategory category, ServerLevel level, LevelChunk chunk,
                                                       NaturalSpawner.SpawnPredicate extraTest,
                                                       NaturalSpawner.AfterSpawnCallback callback, CallbackInfo ci) {
    }

    @HookFor(value = Hooks.Feature.SPAWNING, yieldsUntil = "skein$spawnCategoryForPositionEnd")
    @Inject(method = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V",
            at = @At("HEAD"))
    private static void skein$spawnCategoryForPositionStart(MobCategory category, ServerLevel level, ChunkAccess chunk,
                                                            BlockPos start, NaturalSpawner.SpawnPredicate extraTest,
                                                            NaturalSpawner.AfterSpawnCallback callback,
                                                            CallbackInfo ci) {
    }

    @HookFor({})
    @Inject(method = "spawnCategoryForPosition(Lnet/minecraft/world/entity/MobCategory;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/NaturalSpawner$SpawnPredicate;Lnet/minecraft/world/level/NaturalSpawner$AfterSpawnCallback;)V",
            at = @At("TAIL"))
    private static void skein$spawnCategoryForPositionEnd(MobCategory category, ServerLevel level, ChunkAccess chunk,
                                                          BlockPos start, NaturalSpawner.SpawnPredicate extraTest,
                                                          NaturalSpawner.AfterSpawnCallback callback,
                                                          CallbackInfo ci) {
    }
}
