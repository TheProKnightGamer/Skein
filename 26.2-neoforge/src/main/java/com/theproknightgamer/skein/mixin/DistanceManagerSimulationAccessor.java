package com.theproknightgamer.skein.mixin;

import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The tracker of simulated chunks behind {@code forEachEntityTickingChunk}; see {@link TickingWalkMixin}. */
@Mixin(DistanceManager.class)
public interface DistanceManagerSimulationAccessor {

    @Accessor("simulationChunkTracker")
    SimulationChunkTracker skein$simulationChunkTracker();
}
