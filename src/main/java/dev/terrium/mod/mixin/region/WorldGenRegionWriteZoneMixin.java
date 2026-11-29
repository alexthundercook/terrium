package dev.terrium.mod.mixin.region;

import dev.terrium.mod.region.RegionWriteZone;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * {@code WorldGenRegion.ensureCanWrite(pos)} is {@code isWithinWriteZone(pos) && !center.isUpgrading()}
 * when the center is not upgrading (else it also tests the Y). The write zone is the square of
 * chunks within {@code writeRadius} of the centre (chessboard), so a chunk rectangle is inside
 * it iff its two extreme corners are.
 */
@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionWriteZoneMixin implements RegionWriteZone {
    @Shadow @Final private ChunkAccess center;
    @Shadow @Final private int centerChunkX;
    @Shadow @Final private int centerChunkZ;
    @Shadow @Final private int writeRadius;

    @Override
    public boolean terrium$canWriteAll(final int minChunkX, final int minChunkZ, final int maxChunkX, final int maxChunkZ) {
        int r = this.writeRadius;
        return minChunkX - this.centerChunkX >= -r && maxChunkX - this.centerChunkX <= r
            && minChunkZ - this.centerChunkZ >= -r && maxChunkZ - this.centerChunkZ <= r
            && minChunkX <= maxChunkX && minChunkZ <= maxChunkZ
            && !this.center.isUpgrading();
    }
}
