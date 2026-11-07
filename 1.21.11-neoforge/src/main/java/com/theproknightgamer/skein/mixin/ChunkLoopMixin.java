package com.theproknightgamer.skein.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.ChunkTicker;
import com.theproknightgamer.skein.core.DimensionTicker;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Random ticks, lifted out of vanilla's chunk loop.
 *
 * <p>Vanilla walks its ticking chunks, offering each to the mob spawner, and
 * then random-ticks the block-ticking ones. Only the random ticks can be split
 * by cells -- the spawner's caps are a running total over the whole level, so
 * it is split another way ({@link SpawnLoopMixin}) -- and the walk below files
 * each chunk instead of ticking it, and the
 * phase runs before {@code tickChunks} goes on to broadcast, so a block a
 * random tick changed reaches clients in the tick that changed it.
 *
 * <p>1.21.11 ticks the block-ticking chunks through a lambda handed to
 * {@code ChunkMap.forEachBlockTickingChunk}, so the {@code tickChunk} call is
 * no longer in this method's bytecode; the walk itself is wrapped, and the
 * walk still happens through whatever else wraps it.
 *
 * <p>Below the default priority on purpose. MixinExtras nests wrappers of one
 * call by priority, lowest innermost, so another mod's wrapper around the walk
 * stays outside this one: it runs on the server thread and decides whether the
 * walk happens at all before Skein files anything.
 */
@HookFor(Hooks.Feature.RANDOM_TICKS)
@Mixin(value = ServerChunkCache.class, priority = 900)
public abstract class ChunkLoopMixin {

    @Shadow @Final public ServerLevel level;

    @Inject(method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;J)V", at = @At("HEAD"))
    private void skein$beginRandomTicks(ProfilerFiller profiler, long timeInhabited, CallbackInfo ci) {
        ChunkTicker.begin(this.level);
    }

    @WrapOperation(
            method = "tickChunks(Lnet/minecraft/util/profiling/ProfilerFiller;J)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/server/level/ChunkMap;forEachBlockTickingChunk(Ljava/util/function/Consumer;)V"))
    private void skein$collectRandomTicks(ChunkMap map, Consumer<LevelChunk> vanillaTick, Operation<Void> original) {
        int randomTickSpeed = this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
        ServerLevel level = this.level;
        Consumer<LevelChunk> action = ChunkTicker.collecting(level)
                ? chunk -> ChunkTicker.collect(level, chunk)
                : vanillaTick;
        if (!skein$walkOnPool(map, action, original)) {
            original.call(map, action);
        }
        ChunkTicker.finish(level, randomTickSpeed);
    }

    /** This tick's chunks from the walk on the pool, and the walk's own, when they are compared. */
    @Unique private final List<LevelChunk> skein$walked = new ArrayList<>();
    @Unique private final List<LevelChunk> skein$ownWalk = new ArrayList<>();
    @Unique private int skein$walks;
    /** Set for good once the two walks differ: another mod has changed which chunks the walk visits. */
    @Unique private boolean skein$walkDiffers;

    /**
     * Visits the walk's chunks with their holders looked up on the pool
     * ({@link ChunkScan.TickingWalk}), in the walk's order.
     *
     * <p>That replaces the walk below this wrapper, so its first eight answers,
     * and one a minute after that, are compared with the walk's own: a mod that
     * changes which chunks it visits, or what it asks a holder, keeps its walk.
     *
     * @return false, having visited nothing, to leave the walk to vanilla
     */
    @Unique
    private boolean skein$walkOnPool(ChunkMap map, Consumer<LevelChunk> action, Operation<Void> original) {
        if (this.skein$walkDiffers || !ChunkScan.eligible() || DimensionTicker.isQuarantined(this.level)) {
            return false;
        }
        List<LevelChunk> chunks = this.skein$walked;
        try {
            if (!((ChunkScan.TickingWalk) map).skein$scanBlockTickingChunks(chunks)) {
                return false;
            }
            int walk = this.skein$walks++;
            if (walk < 8 || walk % 1200 == 0 || ChunkScan.compareEveryWalk) {
                List<LevelChunk> own = this.skein$ownWalk;
                try {
                    original.call(map, (Consumer<LevelChunk>) own::add);
                    boolean same = own.equals(chunks);
                    ChunkScan.countComparison(same);
                    if (!same) {
                        this.skein$walkDiffers = true;
                        Skein.LOGGER.info("Skein: another mod changes which chunks {}'s chunk tick visits; that walk "
                                + "stays on the level's own thread.", this.level.dimension().identifier());
                        return false;
                    }
                } finally {
                    own.clear();
                }
            }
            for (int i = 0; i < chunks.size(); i++) {
                action.accept(chunks.get(i));
            }
            return true;
        } finally {
            chunks.clear();
        }
    }
}
