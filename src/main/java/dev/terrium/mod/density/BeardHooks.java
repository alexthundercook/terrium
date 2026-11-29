package dev.terrium.mod.density;

import dev.terrium.mod.TerriumMod;
import dev.terrium.mod.compat.LoadConflicts;
import dev.terrium.mod.compat.LoadConflicts.Reach;
import net.minecraft.world.level.levelgen.Beardifier;

/**
 * Which of the mod's Beardifier shortcuts other mods' injectors leave exact
 * ({@link LoadConflicts#reach}). Without another mod both hold.
 *
 * <p>Vanilla's {@code sampleVolume} fills the buffer, then, inside the affected box, calls
 * {@code sampleValueUnchecked} at each point. A mod that hooks {@code sampleValueUnchecked}
 * (Moog's Structure Lib wraps it to add its own terrain adaptation) sees one call per point in
 * the box, so {@link #LANES} is false and vanilla's loop runs; outside the box, where vanilla
 * makes no call, the zero leaf and the sky cap stay exact. A mod that injects into
 * {@code sampleVolume} (Integrated API adds its own terrain at RETURN, over the whole volume,
 * whatever the box) needs the call itself, on vanilla's volume, so {@link #SKIPPABLE} is false.
 * An overwrite is not an injector: a foreign overwrite of {@code sampleValueUnchecked} (C2ME's and
 * Moonrise's return vanilla's value faster) is skipped as vanilla's body is.
 */
public final class BeardHooks {
    /**
     * {@code BeardLanes} may stand in for vanilla's loop in {@code sampleVolume}: no other mod
     * hooks {@code sampleValueUnchecked}, and every other mod's injector of {@code sampleVolume}
     * runs at its boundary, where the lanes leave the buffer exactly as the loop does.
     */
    public static final boolean LANES;

    /**
     * {@code sampleVolume} may be skipped where its result is known to be all {@code +0.0F}
     * ({@link BeardZeroLeaf}) or called on a part of vanilla's volume ({@link SkyCap}): no other
     * mod injects into it.
     */
    public static final boolean SKIPPABLE;

    static {
        boolean lanes = false;
        boolean skippable = false;
        try {
            Reach volume = LoadConflicts.reach(Beardifier.class, "sampleVolume");
            lanes = volume != Reach.BODY && LoadConflicts.reach(Beardifier.class, "sampleValueUnchecked") == Reach.NONE;
            skippable = volume == Reach.NONE;
        } catch (RuntimeException | LinkageError e) {
            // A target or mixin that cannot be inspected is not known to leave the shortcuts exact.
        }

        LANES = lanes;
        SKIPPABLE = skippable;
        if (!lanes || !skippable) {
            TerriumMod.LOG.info("Beardifier has other mods' injectors: lanes {}, zero leaf and sky cap skip {}", lanes ? "on" : "off (vanilla's loop runs)", skippable ? "on" : "off (sampleVolume runs on vanilla's volume)");
        }
    }

    private BeardHooks() {
    }
}
