package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.BiomePresence;
import dev.terrium.mod.region.RegionPresenceHolder;
import net.minecraft.server.level.WorldGenRegion;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** The region's {@link BiomePresence}, created on first use by the region's own thread. */
@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionPresenceMixin implements RegionPresenceHolder {
    @Unique private @Nullable BiomePresence terrium$presence;

    @Override
    public BiomePresence terrium$biomePresence() {
        BiomePresence p = this.terrium$presence;
        if (p == null) {
            p = new BiomePresence();
            this.terrium$presence = p;
        }
        return p;
    }
}
