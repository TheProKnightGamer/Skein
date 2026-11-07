package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.core.ChunkScan;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What {@code SectionStorage.flush(ChunkPos)} tests before writing; see {@link ChunkScan#maySave}. */
@Mixin(SectionStorage.class)
public interface SectionDirtAccessor extends ChunkScan.Dirt {

    @Override
    @Accessor("dirty")
    LongLinkedOpenHashSet skein$dirty();

    @Override
    @Accessor("levelHeightAccessor")
    LevelHeightAccessor skein$heightAccessor();
}
