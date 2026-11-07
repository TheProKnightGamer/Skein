package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.ChunkScan;
import com.theproknightgamer.skein.core.LookupTickets;

/**
 * The chunk tick's walk with its holders looked up on the pool, against the
 * walk itself, every tick of the stress run: the same chunks, in the same order.
 * And every parked lookup ticket dropped as a repeat must already be in its
 * chunk's list.
 */
public final class TickingWalkVerification {
    private TickingWalkVerification() {}

    private static int previousMin;
    private static long walksBefore;
    private static long comparedBefore;
    private static long differedBefore;
    private static long repeatsBefore;
    private static long missingBefore;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void start() {
        previousMin = ChunkScan.minTickingChunks;
        // The test world is small; take the pool path at any size.
        ChunkScan.minTickingChunks = 1;
        ChunkScan.compareEveryWalk = true;
        walksBefore = ChunkScan.tickingWalks();
        comparedBefore = ChunkScan.tickingCompared();
        differedBefore = ChunkScan.tickingDiffered();
        LookupTickets.count = true;
        repeatsBefore = LookupTickets.repeats();
        missingBefore = LookupTickets.missing();
    }

    static String verify() {
        ChunkScan.compareEveryWalk = false;
        ChunkScan.minTickingChunks = previousMin;
        long walks = ChunkScan.tickingWalks() - walksBefore;
        long compared = ChunkScan.tickingCompared() - comparedBefore;
        long differed = ChunkScan.tickingDiffered() - differedBefore;
        check(differed == 0, differed + " of " + compared + " chunk-tick walks on the pool differed from the walk's own");
        check(walks >= 50 && compared >= walks, "chunk-tick walks on the pool: " + walks + ", compared: " + compared);
        LookupTickets.count = false;
        long repeats = LookupTickets.repeats() - repeatsBefore;
        long missing = LookupTickets.missing() - missingBefore;
        check(missing == 0, missing + " of " + repeats + " lookup tickets dropped as repeats were not in the chunk's list");
        check(repeats > 0, "no parked lookup ticket was dropped as a repeat");
        Skein.LOGGER.info("Ticking walk verification passed: {} chunk-tick walks on the pool matched the walk's own, "
                + "chunk for chunk in order; {} parked lookup tickets dropped as repeats, each already in its "
                + "chunk's list", compared, repeats);
        return compared + " chunk-tick walks, " + repeats + " repeated lookup tickets";
    }
}
