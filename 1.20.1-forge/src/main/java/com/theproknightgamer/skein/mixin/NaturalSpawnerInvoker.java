package com.theproknightgamer.skein.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import javax.annotation.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/**
 * The private steps of {@code NaturalSpawner.spawnCategoryForPosition} and of
 * its census, for {@link com.theproknightgamer.skein.core.NaturalSpawns}: it
 * runs those loops in halves on different threads, and each half calls
 * vanilla's own steps rather than copies of them, so whatever another mod
 * changed inside one still applies.
 */
@Mixin(NaturalSpawner.class)
public interface NaturalSpawnerInvoker {

    /** The categories {@code spawnForChunk} walks, in its order. */
    @Accessor("SPAWNING_CATEGORIES")
    static MobCategory[] skein$spawningCategories() {
        throw new AssertionError("mixin accessor");
    }

    @Invoker("getRoughBiome")
    static Biome skein$getRoughBiome(BlockPos pos, ChunkAccess chunk) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("getRandomPosWithin")
    static BlockPos skein$getRandomPosWithin(Level level, LevelChunk chunk) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("isRightDistanceToPlayerAndSpawnPoint")
    static boolean skein$isRightDistanceToPlayerAndSpawnPoint(ServerLevel level, ChunkAccess chunk,
                                                             BlockPos.MutableBlockPos pos, double distanceSqr) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("getRandomSpawnMobAt")
    static Optional<MobSpawnSettings.SpawnerData> skein$getRandomSpawnMobAt(ServerLevel level,
            StructureManager structures, ChunkGenerator generator, MobCategory category, RandomSource random,
            BlockPos pos) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("isValidSpawnPostitionForType")
    static boolean skein$isValidSpawnPositionForType(ServerLevel level, MobCategory category,
            StructureManager structures, ChunkGenerator generator, MobSpawnSettings.SpawnerData data,
            BlockPos.MutableBlockPos pos, double distanceSqr) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("getMobForSpawn")
    static @Nullable Mob skein$getMobForSpawn(ServerLevel level, EntityType<?> type) {
        throw new AssertionError("mixin invoker");
    }

    @Invoker("isValidPositionForMob")
    static boolean skein$isValidPositionForMob(ServerLevel level, Mob mob, double distanceSqr) {
        throw new AssertionError("mixin invoker");
    }
}
