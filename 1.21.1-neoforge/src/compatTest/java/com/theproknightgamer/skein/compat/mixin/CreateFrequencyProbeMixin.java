package com.theproknightgamer.skein.compat.mixin;

import com.theproknightgamer.skein.compat.CreateWorldgenVerification;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** The Create world-generation run's count of redstone-link frequency lookups. */
@Pseudo
@Mixin(targets = "com.simibubi.create.content.redstone.link.RedstoneLinkNetworkHandler$Frequency", remap = false)
abstract class CreateFrequencyProbeMixin {
    @Inject(method = "of", at = @At("HEAD"))
    private static void skeinTest$lookup(ItemStack stack, CallbackInfoReturnable<Object> cir) {
        CreateWorldgenVerification.frequencyLookup();
    }
}
