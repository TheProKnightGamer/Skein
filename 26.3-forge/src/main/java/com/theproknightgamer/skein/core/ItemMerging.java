package com.theproknightgamer.skein.core;

import com.theproknightgamer.skein.Skein;
import net.minecraft.world.entity.Entity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * How far a dropped item looks for another to merge with, where another mod
 * widens vanilla's box.
 *
 * <p>Vanilla merges an item with those inside its own box grown by half a
 * block sideways, and an item's cluster reach ({@code minecraft:item=2} in
 * {@code entities.clusterTypes}) covers that with room to spare. Two mods that
 * exist to cut the number of item entities grow the box: Get It Together,
 * Drops! to two blocks every way by default and up to five hundred, and
 * Staaaaaaaaaaaack to a block and a quarter sideways and up to ten. The cluster
 * tier runs two items at the same instant once they are further apart than
 * their reach, and with the wider box both can merge with the same third item
 * -- one stack counted twice, or lost. A wide enough box crosses a grid cell's
 * margin too.
 *
 * <p>So an item reaches at least as far as those mods let it merge. Their
 * settings are read once a tick, on the server thread before any level ticks:
 * both can be changed while the server runs, and a pass must plan with the
 * value its items will merge by.
 */
public final class ItemMerging {
    private ItemMerging() {}

    /** The widest box any installed mod grows an item's by; zero for vanilla's. */
    private static volatile double horizontal;
    private static volatile double vertical;

    private static final class Reflect {
        static final Field GITD_RADIUS;
        static final Field GITD_CHECK_Y;
        static final Field STXCK_CONFIG;
        static final Method STXCK_HORIZONTAL;
        static final Method STXCK_VERTICAL;

        static {
            Field radius = null;
            Field checkY = null;
            try {
                Class<?> config = Class.forName("bl4ckscor3.mod.getittogetherdrops.GetItTogetherDropsConfig",
                        true, ItemMerging.class.getClassLoader());
                radius = config.getField("radius");
                checkY = config.getField("checkY");
            } catch (Throwable absent) {
                radius = null;
                checkY = null;
            }
            GITD_RADIUS = radius;
            GITD_CHECK_Y = checkY;

            Field holder = null;
            Method h = null;
            Method v = null;
            try {
                Class<?> stxck = Class.forName("me.frankv.staaaaaaaaaaaack.Stxck", true,
                        ItemMerging.class.getClassLoader());
                holder = stxck.getField("commonConfig");
                h = holder.getType().getMethod("getMaxMergeDistanceHorizontal");
                v = holder.getType().getMethod("getMaxMergeDistanceVertical");
            } catch (Throwable absent) {
                holder = null;
            }
            STXCK_CONFIG = holder;
            STXCK_HORIZONTAL = h;
            STXCK_VERTICAL = v;
            if (GITD_RADIUS != null || STXCK_CONFIG != null) {
                Skein.LOGGER.info("Skein: {} widens how far dropped items merge; their reach in parallel "
                                + "passes follows its setting",
                        GITD_RADIUS != null && STXCK_CONFIG != null ? "Get It Together, Drops! and Staaaaaaaaaaaack"
                                : GITD_RADIUS != null ? "Get It Together, Drops!" : "Staaaaaaaaaaaack");
            }
        }
    }

    /** Re-reads the other mods' settings. Server thread, before any level ticks. */
    public static void refresh() {
        double h = 0.0;
        double v = 0.0;
        try {
            if (Reflect.GITD_RADIUS != null) {
                double radius = Reflect.GITD_RADIUS.getDouble(null);
                h = Math.max(h, radius);
                if (Reflect.GITD_CHECK_Y.getBoolean(null)) {
                    v = Math.max(v, radius);
                }
            }
        } catch (Throwable unreadable) {
            // Left at vanilla's box for this tick; the mod applies its own default.
        }
        try {
            Object config = Reflect.STXCK_CONFIG == null ? null : Reflect.STXCK_CONFIG.get(null);
            if (config != null) {
                h = Math.max(h, ((Number) Reflect.STXCK_HORIZONTAL.invoke(config)).doubleValue());
                v = Math.max(v, ((Number) Reflect.STXCK_VERTICAL.invoke(config)).doubleValue());
            }
        } catch (Throwable notLoaded) {
            // A config value read before the file is loaded throws; the mod is
            // not merging by it yet either.
        }
        horizontal = finite(h);
        vertical = finite(v);
    }

    private static double finite(double value) {
        return Double.isFinite(value) && value > 0.0 ? value : 0.0;
    }

    /**
     * How far apart, as a Chebyshev distance between positions, this item and
     * another can be and still merge; zero where vanilla's box applies. The
     * boxes overlap when the other's position is within the grown box plus
     * its own half-width sideways, or its height above and below.
     */
    public static double reach(Entity item) {
        double h = horizontal;
        double v = vertical;
        if (h <= 0.0 && v <= 0.0) {
            return 0.0;
        }
        return Math.max(h + item.getBbWidth(), v + item.getBbHeight());
    }
}
