package com.theproknightgamer.skein.mixin;

import com.theproknightgamer.skein.core.SkeinVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Exposes whether a villager's trades are still to be rolled, so the entity
 * split can keep that tick on the level thread. (Before 26.3 it also exposed
 * the level-up flag a trade set; 26.3 levels up inside the trade.) See
 * {@code EntityTicker#isPinned}.
 */
@Mixin(Villager.class)
public abstract class VillagerMixin extends AbstractVillager implements SkeinVillager {

    protected VillagerMixin(EntityType<? extends AbstractVillager> type, Level level) {
        super(type, level);
    }

    @Override
    public boolean skein$levelsUpThisTick() {
        // Also a villager past the first level with no trades yet -- summoned,
        // or loaded without them: its first getOffers() rolls the trades of its
        // level, a cartographer's explorer map among them.
        // 26.3 levels a villager up inside the trade itself (rewardTradeXp), on
        // the server thread before the levels tick, so no tick-time level-up is
        // left to catch.
        return this.offers == null && ((Villager) (Object) this).getVillagerData().level() >= 2;
    }
}
