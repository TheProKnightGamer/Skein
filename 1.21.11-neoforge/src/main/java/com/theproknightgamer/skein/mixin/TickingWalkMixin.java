package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMaps;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.Arrays;
import java.util.List;

/** {@code forEachBlockTickingChunk}'s and {@code collectSpawningChunks}' chunks, looked up on the pool; see {@link ChunkScan.TickingWalk}. */
@HookFor(Hooks.Feature.CHUNK_SCAN)
@Mixin(ChunkMap.class)
public abstract class TickingWalkMixin implements ChunkScan.TickingWalk {

    @Shadow @Final ServerLevel level;

    @Shadow private volatile Long2ObjectLinkedOpenHashMap<ChunkHolder> visibleChunkMap;

    @Shadow public abstract DistanceManager getDistanceManager();

    @Shadow @Final private TicketStorage ticketStorage;

    @Shadow private boolean anyPlayerCloseEnoughForSpawningInternal(ChunkPos pos) {
        throw new AssertionError("shadow");
    }

    @Unique private long[] skein$keys = new long[0];
    @Unique private LevelChunk[] skein$chunks = new LevelChunk[0];

    @Override
    public boolean skein$scanBlockTickingChunks(List<LevelChunk> out) {
        Long2ByteMap levels = ((SimulationChunksAccessor) ((DistanceManagerSimulationAccessor) getDistanceManager())
                .skein$simulationChunkTracker()).skein$chunks();
        if (levels.size() < ChunkScan.minTickingChunks) {
            return false;
        }
        long[] keys = this.skein$keys;
        if (keys.length < levels.size()) {
            keys = this.skein$keys = new long[levels.size() + (levels.size() >> 2)];
        }
        // The walk's own iteration: forEachEntityTickingChunk visits the levels in this order.
        int count = 0;
        for (Long2ByteMap.Entry entry : Long2ByteMaps.fastIterable(levels)) {
            if (ChunkLevel.isEntityTicking(entry.getByteValue())) {
                keys[count++] = entry.getLongKey();
            }
        }
        if (count < ChunkScan.minTickingChunks) {
            return false;
        }
        LevelChunk[] chunks = this.skein$chunks;
        if (chunks.length < count) {
            chunks = this.skein$chunks = new LevelChunk[keys.length];
        }
        long[] lookups = keys;
        LevelChunk[] found = chunks;
        Long2ObjectLinkedOpenHashMap<ChunkHolder> visible = this.visibleChunkMap;
        ChunkScan.countTickingWalk();
        ChunkScan.run(this.level, count, i -> {
            ChunkHolder holder = visible.get(lookups[i]);
            found[i] = holder == null ? null : holder.getTickingChunk();
        });
        for (int i = 0; i < count; i++) {
            if (found[i] != null) {
                out.add(found[i]);
            }
        }
        // The array is kept for the next tick, not the chunks in it.
        Arrays.fill(found, 0, count, null);
        return true;
    }

    @Override
    public boolean skein$scanSpawningChunks(List<LevelChunk> out) {
        LongIterator candidates = getDistanceManager().getSpawnCandidateChunks();
        long[] keys = this.skein$keys;
        int count = 0;
        while (candidates.hasNext()) {
            if (count == keys.length) {
                keys = this.skein$keys = Arrays.copyOf(keys, Math.max(64, count + (count >> 1)));
            }
            keys[count++] = candidates.nextLong();
        }
        if (count < ChunkScan.minSpawningChunks) {
            // Each call hands out a fresh iterator, so vanilla's walk can still make its own.
            return false;
        }
        LevelChunk[] chunks = this.skein$chunks;
        if (chunks.length < count) {
            chunks = this.skein$chunks = new LevelChunk[keys.length];
        }
        long[] lookups = keys;
        LevelChunk[] found = chunks;
        Long2ObjectLinkedOpenHashMap<ChunkHolder> visible = this.visibleChunkMap;
        ChunkScan.countTickingWalk();
        ChunkScan.run(this.level, count, i -> found[i] = skein$spawningChunk(visible.get(lookups[i])));
        for (int i = 0; i < count; i++) {
            if (found[i] != null) {
                out.add(found[i]);
            }
        }
        Arrays.fill(found, 0, count, null);
        return true;
    }

    /** The body of {@code collectSpawningChunks}' loop, NeoForge's forced spawning included. */
    @Unique
    private LevelChunk skein$spawningChunk(ChunkHolder holder) {
        if (holder == null) {
            return null;
        }
        LevelChunk chunk = holder.getTickingChunk();
        if (chunk != null && (this.anyPlayerCloseEnoughForSpawningInternal(holder.getPos())
                || this.ticketStorage.shouldForceNaturalSpawning(holder.getPos()))) {
            return chunk;
        }
        return null;
    }
}
