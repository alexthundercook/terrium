package dev.terrium.mod.material;

import net.minecraft.world.level.levelgen.synth.Noise;

/**
 * Per-thread one-entry memo of {@code MaterialSystem.getBand}'s clay-band offset.
 *
 * <p>The offset is {@code Math.round(noise.get(x, 0, z) * 4)}: a pure function of the
 * noise instance and the column. buildSurface evaluates the bandlands rule for many
 * consecutive blocks of one column, so it asks for the same (noise, x, z) again and
 * again. The memo is keyed on all three and lives in a thread-local, so threads never
 * share it.
 */
public final class BandMemo {
    private static final ThreadLocal<BandMemo> MEMO = ThreadLocal.withInitial(BandMemo::new);

    private Noise noise;
    private int x;
    private int z;
    private int offset;

    private BandMemo() {
    }

    public static int offset(final Noise noise, final int x, final int z) {
        BandMemo memo = MEMO.get();
        if (memo.noise == noise && memo.x == x && memo.z == z) {
            return memo.offset;
        }

        int offset = Math.round(noise.get(x, 0.0, z) * 4.0F);
        memo.noise = noise;
        memo.x = x;
        memo.z = z;
        memo.offset = offset;
        return offset;
    }
}
