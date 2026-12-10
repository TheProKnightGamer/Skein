package com.theproknightgamer.skein.mixin;

import net.minecraft.world.entity.MobCategory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** One player's mob counts, a private class inside {@code LocalMobCapCalculator}; see {@link LocalMobCapCalculatorAccessor}. */
@Mixin(targets = "net.minecraft.world.level.LocalMobCapCalculator$MobCounts")
public interface MobCountsInvoker {

    @Invoker("canSpawn")
    boolean skein$canSpawn(MobCategory category);
}
