package dev.terrium.mod.region;

/** Implemented by {@code WorldGenRegion} (mixin {@code WorldGenRegionWriteZoneMixin}). */
public interface RegionWriteZone {
    /**
     * True when {@code ensureCanWrite(pos)} is true for every position whose chunk lies in
     * {@code [minChunkX, maxChunkX] x [minChunkZ, maxChunkZ]}: the box lies inside the region's
     * write zone and the centre chunk is not upgrading. (Then {@code ensureCanWrite} neither logs
     * nor refuses.) False means "unknown": call {@code ensureCanWrite} per position.
     */
    boolean terrium$canWriteAll(int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ);
}
