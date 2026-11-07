package com.theproknightgamer.skein.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.compat.ChunkScanVerification;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** The save sweep: what it offered, and afterwards every holder it did not; see {@link ChunkScanVerification}. */
@Mixin(ChunkMap.class)
abstract class ChunkSaveProbeMixin {
    @Shadow @Final ServerLevel level;

    @Inject(method = "processUnloads", at = @At("HEAD"))
    private void skeinTest$beginSweep(BooleanSupplier hasMoreTime, CallbackInfo ci) {
        if (ChunkScanVerification.active(this.level)) ChunkScanVerification.beginSweep();
    }

    /** All the time in the world, so a sweep ends only at its twentieth save or its last holder. */
    @WrapOperation(method = "processUnloads", at = @At(value = "INVOKE",
            target = "Ljava/util/function/BooleanSupplier;getAsBoolean()Z"))
    private boolean skeinTest$noDeadline(BooleanSupplier hasMoreTime, Operation<Boolean> original) {
        return ChunkScanVerification.active(this.level) || original.call(hasMoreTime);
    }

    @WrapOperation(method = "processUnloads", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;saveChunkIfNeeded(Lnet/minecraft/server/level/ChunkHolder;)Z"))
    private boolean skeinTest$offered(ChunkMap self, ChunkHolder holder, Operation<Boolean> original) {
        boolean saved = original.call(self, holder);
        if (ChunkScanVerification.active(this.level)) ChunkScanVerification.offered(holder, saved);
        return saved;
    }

    @Inject(method = "processUnloads", at = @At("RETURN"))
    private void skeinTest$endSweep(BooleanSupplier hasMoreTime, CallbackInfo ci) {
        if (ChunkScanVerification.active(this.level)) ChunkScanVerification.endSweep((ChunkMap) (Object) this);
    }
}
