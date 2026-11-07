package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.core.LookupTickets;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.SortedArraySet;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * The one-tick ticket a chunk lookup leaves, added once per purge; see
 * {@link LookupTickets}.
 */
@Mixin(DistanceManager.class)
public abstract class LookupTicketMixin implements LookupTickets.Once {

    @Shadow private long ticketTickCounter;
    @Shadow @Final private Long2ObjectOpenHashMap<SortedArraySet<Ticket<?>>> tickets;

    @Shadow public abstract <T> void addTicket(TicketType<T> type, ChunkPos pos, int level, T value);

    /** The lookup tickets added since the purge last moved the counter: position to a bit per level. */
    @Unique private final Long2LongOpenHashMap skein$added = new Long2LongOpenHashMap();
    @Unique private long skein$addedAt = Long.MIN_VALUE;

    @Override
    public void skein$addLookupTicket(ChunkPos pos, int level) {
        if (this.skein$addedAt != this.ticketTickCounter) {
            this.skein$added.clear();
            this.skein$addedAt = this.ticketTickCounter;
        }
        long key = pos.toLong();
        long bit = 1L << (level & 63);
        long levels = this.skein$added.get(key);
        if ((levels & bit) != 0) {
            if (LookupTickets.count) {
                LookupTickets.repeated(this.tickets.get(key), level);
            }
            return;
        }
        this.skein$added.put(key, levels | bit);
        this.addTicket(TicketType.UNKNOWN, pos, level, pos);
    }
}
