package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.SkeinConfig;
import com.theproknightgamer.skein.core.HookFor;
import com.theproknightgamer.skein.core.Hooks;
import com.theproknightgamer.skein.core.LookupTickets;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * The one-tick ticket a chunk lookup leaves, added once per purge; see
 * {@link LookupTickets}. This version keeps no count of its purges, so the
 * purge's first instruction keeps one, and without it every ticket is added.
 */
@HookFor(Hooks.Feature.LOOKUP_TICKETS)
@Mixin(TicketStorage.class)
public abstract class LookupTicketMixin implements LookupTickets.Once {

    @Shadow @Final private Long2ObjectOpenHashMap<List<Ticket>> tickets;

    @Unique private long skein$purges;
    /** The lookup tickets added since the last purge: position to a bit per level. */
    @Unique private final Long2LongOpenHashMap skein$added = new Long2LongOpenHashMap();
    @Unique private long skein$addedAt = -1;

    @Inject(method = "purgeStaleTickets", at = @At("HEAD"))
    private void skein$countPurge(ChunkMap map, CallbackInfo ci) {
        this.skein$purges++;
    }

    @Override
    public void skein$addLookupTicket(ChunkPos pos, int level) {
        if (SkeinConfig.Live.lookupTicketsOnce) {
            if (this.skein$addedAt != this.skein$purges) {
                this.skein$added.clear();
                this.skein$addedAt = this.skein$purges;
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
        }
        ((TicketStorage) (Object) this).addTicket(new Ticket(TicketType.UNKNOWN, level), pos);
    }
}
