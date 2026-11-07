package com.theproknightgamer.skein.mixin;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Each simulated chunk's level, which {@code DistanceManager.forEachEntityTickingChunk} walks. */
@Mixin(SimulationChunkTracker.class)
public interface SimulationChunksAccessor {

    @Accessor("chunks")
    Long2ByteMap skein$chunks();
}
