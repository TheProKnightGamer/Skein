package com.theproknightgamer.skein.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.DimensionTicker;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.TickContext;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Arrays;

/**
 * The visible holders as an array, and the save sweep over just the holders it
 * could act on; see {@link ChunkScan}.
 *
 * <p>The array is rebuilt when {@code visibleChunkMap} is a different object
 * from the one it was built from. Vanilla never changes that map in place: it
 * edits {@code updatingChunkMap} and, when that has changed, publishes a clone
 * of it as the new visible map ({@code promoteChunkMap}).
 */
@HookFor(Hooks.Feature.CHUNK_SCAN)
@Mixin(ChunkMap.class)
public abstract class ChunkMapScanMixin implements ChunkScan.Visible {

    @Shadow @Final ServerLevel level;

    @Shadow private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow @Final private PoiManager poiManager;

    @Shadow @Final private Long2LongMap chunkSaveCooldowns;

    @Unique private Long2ObjectLinkedOpenHashMap<ChunkHolder> skein$visibleSource;
    @Unique private ChunkHolder[] skein$visible = new ChunkHolder[0];
    @Unique private int skein$visibleCount;
    @Unique private boolean[] skein$maySave = new boolean[0];

    @Override
    public ChunkHolder[] skein$visibleHolders() {
        skein$refreshVisible();
        return this.skein$visible;
    }

    @Override
    public int skein$visibleCount() {
        skein$refreshVisible();
        return this.skein$visibleCount;
    }

    @Override
    public Object skein$visibleSource() {
        skein$refreshVisible();
        return this.skein$visibleSource;
    }

    @Override
    public void skein$forgetVisible() {
        if (this.skein$visibleSource != null) {
            Arrays.fill(this.skein$visible, 0, this.skein$visibleCount, null);
            this.skein$visibleCount = 0;
            this.skein$visibleSource = null;
        }
    }

    @Unique
    private void skein$refreshVisible() {
        Long2ObjectLinkedOpenHashMap<ChunkHolder> map = this.visibleChunkMap;
        if (map == this.skein$visibleSource) {
            return;
        }
        int size = map.size();
        ChunkHolder[] array = this.skein$visible;
        if (array.length < size || array.length > Math.max(1024, size * 4)) {
            // Grown with room to spare, and shrunk when a crowd of players leaves.
            array = new ChunkHolder[Math.max(1024, size + (size >> 2))];
        }
        int count = 0;
        for (ChunkHolder holder : map.values()) {
            array[count++] = holder;
        }
        if (array == this.skein$visible) {
            Arrays.fill(array, count, Math.max(count, this.skein$visibleCount), null);
        }
        this.skein$visible = array;
        this.skein$visibleCount = count;
        this.skein$visibleSource = map;
    }

    /**
     * Hands the save sweep at the end of {@code processUnloads} only the
     * holders whose {@code saveChunkIfNeeded} could act ({@link
     * ChunkScan#maySave}), in the map's order. For every other holder vanilla's
     * call returns false having changed nothing, so the sweep saves the same
     * chunks, stopping after the same twenty or when time runs out.
     *
     * <p>Only when the sweep is iterating the visible map: SuperChunk hands it
     * an empty map to switch it off, and saves chunks its own way.
     */
    @WrapOperation(method = "processUnloads(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/objects/ObjectCollection;iterator()Lit/unimi/dsi/fastutil/objects/ObjectIterator;"))
    private ObjectIterator<ChunkHolder> skein$maySaveOnly(ObjectCollection<ChunkHolder> holders,
                                                         Operation<ObjectIterator<ChunkHolder>> original) {
        if (!ChunkScan.eligible() || DimensionTicker.isQuarantined(this.level)) {
            skein$forgetVisible();
            return original.call(holders);
        }
        if (holders != this.visibleChunkMap.values()) {
            return original.call(holders);
        }
        // From the level's own tick, or with the server thread alone in the world
        // (a flushing save): the pool must not be asked for help from anywhere else.
        if (!TickContext.owns(this.level) && (TickContext.current() != null || DimensionTicker.phaseActive())) {
            return original.call(holders);
        }
        skein$refreshVisible();
        int size = this.skein$visibleCount;
        if (size < ChunkScan.minSaveHolders) {
            return original.call(holders);
        }
        ChunkHolder[] visible = this.skein$visible;
        boolean[] may = this.skein$maySave;
        if (may.length < size) {
            may = this.skein$maySave = new boolean[visible.length];
        }
        boolean[] answers = may;
        long now = System.currentTimeMillis();
        Long2LongMap cooldowns = this.chunkSaveCooldowns;
        ChunkScan.Dirt poi = (ChunkScan.Dirt) this.poiManager;
        ChunkScan.runSaveScan(this.level, size,
                i -> answers[i] = ChunkScan.maySave(visible[i], now, cooldowns, poi));
        int count = 0;
        for (int i = 0; i < size; i++) {
            if (answers[i]) {
                count++;
            }
        }
        ChunkHolder[] candidates = new ChunkHolder[count];
        for (int i = 0, at = 0; at < count; i++) {
            if (answers[i]) {
                candidates[at++] = visible[i];
            }
        }
        return ObjectIterators.wrap(candidates);
    }
}
