package com.theproknightgamer.skein.core;

/**
 * Implemented by {@code ServerChunkCache}, whose {@code mainThread} names the
 * thread its level is ticked on; see {@link DimensionTicker#tickOne}.
 */
public interface SkeinChunkSource {

    /** Points {@code mainThread} at {@code owner} and returns the thread it named before. */
    Thread skein$rebindThread(Thread owner);
}
