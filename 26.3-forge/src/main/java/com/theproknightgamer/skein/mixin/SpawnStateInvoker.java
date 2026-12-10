package com.theproknightgamer.skein.mixin;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * The spawn state's cap and spawn-cost checks, which vanilla only hands out
 * as method references to its own loop, and the constructor its census ends
 * in; see {@link com.theproknightgamer.skein.core.NaturalSpawns}.
 */
@Mixin(NaturalSpawner.SpawnState.class)
public interface SpawnStateInvoker {

    @Invoker("<init>")
    static NaturalSpawner.SpawnState skein$create(int spawnableChunks, Object2IntOpenHashMap<MobCategory> counts,
                                                  PotentialCalculator potential, LocalMobCapCalculator caps) {
        throw new AssertionError("mixin invoker");
    }

    @Accessor("localMobCapCalculator")
    LocalMobCapCalculator skein$localMobCaps();

    @Invoker("canSpawn")
    boolean skein$canSpawn(EntityType<?> type, Level level, BlockPos pos, ChunkAccess chunk);

    @Invoker("afterSpawn")
    void skein$afterSpawn(Mob mob, ChunkAccess chunk);

    @Invoker("canSpawnForCategoryLocal")
    boolean skein$canSpawnForCategoryLocal(MobCategory category, ChunkPos pos);
}
