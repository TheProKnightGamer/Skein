package com.theproknightgamer.skein.mixin.compat;

import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.SableCompat;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hands a pool thread its own scratch object for Sable's collision code in
 * place of the one the level owns; see {@link SableCompat}. Priority 1500 so it
 * applies after Sable's own mixin has added the method to {@code Level}.
 */
@HookFor(Hooks.Feature.IN_LEVEL)
@Mixin(value = Level.class, priority = 1500)
public abstract class SableLevelMixin {

    @Inject(method = "sable$getJOMLSink", at = @At("HEAD"), cancellable = true, remap = false)
    private void skein$threadScratch(CallbackInfoReturnable<Object> cir) {
        Object own = SableCompat.ownScratch();
        if (own != null) {
            cir.setReturnValue(own);
        }
    }
}
