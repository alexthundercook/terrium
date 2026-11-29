package dev.terrium.mod.region;

/** Implemented by {@code WorldGenRegion} (mixin): its {@link BiomePresence} (region-confined). */
public interface RegionPresenceHolder {
    BiomePresence terrium$biomePresence();
}
