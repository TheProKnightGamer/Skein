package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import net.minecraft.server.level.ServerLevel;

import java.util.function.IntConsumer;

/**
 * A walk over indices, in slices on the pool, for the questions a phase asks
 * of every item before it can split them: read-only, and about one item each.
 */
public final class Slices {
    private Slices() {}

    /**
     * Runs {@code body} for every index below {@code size}, in slices on the
     * pool. Each helper runs as a worker of {@code level}, so whatever another
     * mod's code does from inside a look (a chunk ticket) is parked, and is
     * applied here afterwards in slice order.
     */
    public static void run(ServerLevel level, int size, IntConsumer body) {
        // A few slices per worker, so a slow one can be picked up by another.
        int slice = Math.max(16, size / (Skein.pool().size() * 4) + 1);
        int slices = (size + slice - 1) / slice;
        DeferredBuffer[] parked = new DeferredBuffer[slices];
        Skein.pool().invokeAll(slices, index -> {
            DeferredBuffer buffer = new DeferredBuffer();
            parked[index] = buffer;
            TickContext.State previous = TickContext.enter(level, true, buffer);
            try {
                for (int i = index * slice, end = Math.min(size, i + slice); i < end; i++) {
                    body.accept(i);
                }
            } finally {
                TickContext.exit(previous);
            }
        });
        DeferredBuffer own = TickContext.deferring() ? TickContext.buffer() : null;
        for (DeferredBuffer buffer : parked) {
            if (buffer == null || buffer.isEmpty()) {
                continue;
            }
            if (own != null) {
                buffer.transferTo(own);
            } else {
                buffer.drain(level);
            }
        }
    }
}
