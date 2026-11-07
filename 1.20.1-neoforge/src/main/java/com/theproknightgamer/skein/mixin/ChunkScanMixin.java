package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.DimensionTicker;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** The chunk tick's two walks over every holder, on the pool; see {@link ChunkScan}. */
@HookFor(Hooks.Feature.CHUNK_SCAN)
@Mixin(ServerChunkCache.class)
public abstract class ChunkScanMixin {

    @Shadow @Final ServerLevel level;

    /**
     * This tick's holders in the order the walk visits them, and each one's
     * ticking chunk. The holders are the chunk map's own array ({@link
     * ChunkScan.Visible}) or, while that is not known to be what the walk
     * iterates, {@link #skein$ownHolders}.
     */
    @Unique private ChunkHolder[] skein$scanHolders = new ChunkHolder[0];
    @Unique private ChunkHolder[] skein$ownHolders = new ChunkHolder[0];
    @Unique private LevelChunk[] skein$scanChunks = new LevelChunk[0];
    /** How many of the arrays' entries this tick filled, to be cleared when it ends. */
    @Unique private int skein$scanFilled;
    /** The visible map last compared with the walk's own holders, and whether they matched. */
    @Unique private Object skein$checkedSource;
    @Unique private boolean skein$walkIsVisible;
    /** Comparisons made; after {@link #SKEIN$CHECKS} that all matched, the walk is taken to be the map. */
    @Unique private int skein$walkChecks;
    @Unique private static final int SKEIN$CHECKS = 8;
    /** Holders whose answers the walk may take from the arrays, or -1 to ask live. */
    @Unique private int skein$scanSize = -1;
    @Unique private int skein$scanNext;

    /**
     * Hands the walk a snapshot of the holders, so that the first holder's
     * question can answer all of them at once. Nothing the walk does changes
     * which holders there are.
     *
     * <p>Vanilla's walk is over the visible map, and the chunk map keeps that
     * as an array until the map is replaced, so the snapshot is usually
     * already made. The walk's own holders are still taken, and compared with
     * the array, for the first few maps: another mod may have changed what
     * {@code getChunks} returns, and then the walk keeps its own snapshot.
     */
    @WrapOperation(method = "tickChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;getChunks()Ljava/lang/Iterable;"))
    private Iterable<ChunkHolder> skein$snapshotHolders(ChunkMap chunkMap, Operation<Iterable<ChunkHolder>> original) {
        this.skein$scanSize = -1;
        if (!ChunkScan.eligible() || DimensionTicker.isQuarantined(this.level)) {
            if (chunkMap instanceof ChunkScan.Visible kept) {
                kept.skein$forgetVisible();
            }
            return original.call(chunkMap);
        }
        ChunkScan.Visible visible = (ChunkScan.Visible) chunkMap;
        Object source = visible.skein$visibleSource();
        ChunkHolder[] snapshot;
        int size;
        if (this.skein$walkIsVisible && (source == this.skein$checkedSource || this.skein$walkChecks >= SKEIN$CHECKS)) {
            snapshot = visible.skein$visibleHolders();
            size = visible.skein$visibleCount();
        } else {
            snapshot = this.skein$ownHolders;
            size = 0;
            for (ChunkHolder holder : original.call(chunkMap)) {
                if (size == snapshot.length) {
                    snapshot = Arrays.copyOf(snapshot, Math.max(1024, size * 2));
                }
                snapshot[size++] = holder;
            }
            this.skein$ownHolders = snapshot;
            if (source != this.skein$checkedSource && this.skein$walkChecks < SKEIN$CHECKS) {
                boolean same = size == visible.skein$visibleCount()
                        && Arrays.equals(snapshot, 0, size, visible.skein$visibleHolders(), 0, size);
                // One that differs settles it for good: whatever replaced the walk keeps it.
                this.skein$walkIsVisible = same;
                this.skein$walkChecks = same ? this.skein$walkChecks + 1 : SKEIN$CHECKS;
                // Not kept once the checks are over: a map long since replaced
                // holds holders, and their chunks, that have been unloaded.
                this.skein$checkedSource = this.skein$walkChecks < SKEIN$CHECKS ? source : null;
            }
        }
        this.skein$scanHolders = snapshot;
        if (this.skein$scanChunks.length < snapshot.length) {
            this.skein$scanChunks = new LevelChunk[snapshot.length];
        }
        this.skein$scanFilled = size;
        this.skein$scanNext = 0;
        this.skein$scanSize = size >= ChunkScan.minHolders ? size : -1;
        return Arrays.asList(snapshot).subList(0, size);
    }

    /**
     * The first holder's question is asked of every holder, on the pool, with
     * the operation the walk itself would have run -- vanilla's, or whatever
     * another mod put in its place. Each answer is handed back only to the
     * holder it belongs to, in step with the snapshot; a walk that falls out of
     * step asks live from there on.
     */
    @WrapOperation(method = "tickChunks", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkHolder;getTickingChunk()Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private LevelChunk skein$scannedTickingChunk(ChunkHolder holder, Operation<LevelChunk> original) {
        int size = this.skein$scanSize;
        if (size < 0) {
            return original.call(holder);
        }
        int index = this.skein$scanNext++;
        ChunkHolder[] holders = this.skein$scanHolders;
        LevelChunk[] chunks = this.skein$scanChunks;
        if (index == 0) {
            ChunkScan.run(this.level, size, i -> chunks[i] = original.call(holders[i]));
        }
        if (index < size && holders[index] == holder) {
            return chunks[index];
        }
        this.skein$scanSize = -1;
        return original.call(holder);
    }

    /**
     * Broadcasts only for the holders with something to broadcast; every other
     * holder's {@code broadcastChanges} would have returned at its first test.
     * After the random-tick phase, which Skein runs just before this.
     */
    @WrapOperation(method = "tickChunks", at = @At(value = "INVOKE",
            target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V"))
    private <E> void skein$broadcastChangedOnly(List<E> entries, Consumer<? super E> broadcast,
                                                 Operation<Void> original) {
        if (!ChunkScan.eligible() || entries.size() < ChunkScan.minHolders
                || DimensionTicker.isQuarantined(this.level)) {
            original.call(entries, broadcast);
            return;
        }
        original.call(ChunkScan.changed(this.level, entries), broadcast);
    }

    @Inject(method = "tickChunks", at = @At("RETURN"))
    private void skein$releaseScan(CallbackInfo ci) {
        // The arrays are kept for the next tick, not the chunks in them. The
        // chunk map's own array is its business.
        if (this.skein$scanHolders == this.skein$ownHolders) {
            Arrays.fill(this.skein$ownHolders, 0, this.skein$scanFilled, null);
        }
        Arrays.fill(this.skein$scanChunks, 0, this.skein$scanFilled, null);
        this.skein$scanFilled = 0;
        this.skein$scanSize = -1;
    }
}
