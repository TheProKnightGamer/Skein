package com.theproknightgamer.skein.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.LocalMobCapCalculator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;
import java.util.Map;

/**
 * The local mob caps' two maps, for {@link com.theproknightgamer.skein.core.NaturalSpawns}:
 * its workers read the counts to tell which chunks are worth planning, and
 * hand back the player lists they worked out so that the cap checks on the
 * level thread find them already made.
 */
@Mixin(LocalMobCapCalculator.class)
public interface LocalMobCapCalculatorAccessor {

    @Accessor("playersNearChunk")
    Long2ObjectMap<List<ServerPlayer>> skein$playersNearChunk();

    /** Player to that player's {@code MobCounts}, a private class; see {@link MobCountsInvoker}. */
    @Accessor("playerMobCounts")
    Map<ServerPlayer, ?> skein$playerMobCounts();
}
