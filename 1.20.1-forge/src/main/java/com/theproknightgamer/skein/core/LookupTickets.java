package com.theproknightgamer.skein.core;

import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.SortedArraySet;
import net.minecraft.world.level.ChunkPos;

import java.util.concurrent.atomic.LongAdder;

/**
 * The lookup tickets a parallel pass parks, added once each.
 *
 * <p>A chunk lookup that loads leaves a one-tick ticket ({@code UNKNOWN}) on
 * the chunk, which is vanilla's way of keeping it loaded until the next tick
 * has had a chance to ask for it again. A worker cannot add it -- the ticket map
 * belongs to the level's thread -- so the lookup parks the ticket, and the
 * level's thread adds it at the barrier. Every worker that missed its own cache
 * for the chunk parks one, pass after pass, and on a busy level the replay was
 * 6% of the level's own thread.
 *
 * <p>Adding the same ticket again before the next purge changes nothing in
 * vanilla: the set already holds an equal ticket, its created tick is set to
 * the counter it already has, and the level it gives the chunk is already
 * there. So after the first, each one is dropped. The first still goes in,
 * at the same point in the drain as before.
 */
public final class LookupTickets {
    private LookupTickets() {}

    /** The distance manager's side, in {@code LookupTicketMixin}. */
    public interface Once {
        /** {@code addTicket(UNKNOWN, pos, level, pos)}, unless that ticket went in since the last purge. */
        void skein$addLookupTicket(ChunkPos pos, int level);
    }

    /** For the in-game suite: count the repeats dropped, and check each one's ticket is there. */
    public static volatile boolean count;
    private static final LongAdder REPEATED = new LongAdder();
    private static final LongAdder MISSING = new LongAdder();

    public static void repeated(SortedArraySet<Ticket<?>> tickets, int level) {
        REPEATED.increment();
        if (tickets != null) {
            for (Ticket<?> ticket : tickets) {
                if (ticket.getType() == TicketType.UNKNOWN && ticket.getTicketLevel() == level) {
                    return;
                }
            }
        }
        MISSING.increment();
    }

    /** Repeats dropped while the chunk held no lookup ticket at that level: none, or a drop changed something. */
    public static long missing() {
        return MISSING.sum();
    }

    /** Lookup tickets dropped as repeats, for the in-game suite. */
    public static long repeats() {
        return REPEATED.sum();
    }
}
