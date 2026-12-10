package com.theproknightgamer.skein.compat;

import com.theproknightgamer.skein.Skein;
import com.theproknightgamer.skein.core.EntityTicker;

/**
 * Entity filing with its questions answered on the pool, against the same
 * questions asked on the level's own thread, for every entity of every
 * parallel entity tick of the stress run: pinned or not, position and reach.
 */
public final class FilingVerification {
    private FilingVerification() {}

    private static int previousMin;
    private static long comparedBefore;
    private static long differedBefore;

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    static void start() {
        previousMin = EntityTicker.minParallelFiling;
        // The stress run's entities are fewer than a busy server's; take the pool path at any count.
        EntityTicker.minParallelFiling = 1;
        EntityTicker.compareFiling = true;
        comparedBefore = EntityTicker.filingCompared();
        differedBefore = EntityTicker.filingDiffered();
    }

    static String verify() {
        EntityTicker.compareFiling = false;
        EntityTicker.minParallelFiling = previousMin;
        long compared = EntityTicker.filingCompared() - comparedBefore;
        long differed = EntityTicker.filingDiffered() - differedBefore;
        check(differed == 0, differed + " of " + compared + " entities were filed differently on the pool");
        check(compared >= 10_000L, "only " + compared + " entities were filed on the pool");
        Skein.LOGGER.info("Filing verification passed: {} entities filed on the pool matched the level thread's "
                + "answers (pinned, position, reach)", compared);
        return compared + " entities filed on the pool";
    }
}
