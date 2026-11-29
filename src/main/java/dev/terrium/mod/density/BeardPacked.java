package dev.terrium.mod.density;

import java.util.List;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;

/** Immutable unpacked copy of the pieces and junctions (safe publication through final fields). */
public final class BeardPacked {
    public static final int T_NONE = 0;
    public static final int T_BURY = 1;
    public static final int T_BEARD_THIN = 2;
    public static final int T_BEARD_BOX = 3;
    public static final int T_ENCAPSULATE = 4;

    public final int pieceCount;
    public final int[] type;
    public final int[] minX;
    public final int[] maxX;
    public final int[] minY;
    public final int[] maxY;
    public final int[] minZ;
    public final int[] maxZ;
    public final int[] groundY;
    /** Conservative block Y range where the piece may contribute a nonzero term. */
    public final int[] yLo;
    public final int[] yHi;
    public final int junctionCount;
    public final int[] jx;
    public final int[] jy;
    public final int[] jz;

    public BeardPacked(final List<Beardifier.Rigid> pieces, final List<JigsawJunction> junctions) {
        int n = pieces.size();
        this.pieceCount = n;
        this.type = new int[n];
        this.minX = new int[n];
        this.maxX = new int[n];
        this.minY = new int[n];
        this.maxY = new int[n];
        this.minZ = new int[n];
        this.maxZ = new int[n];
        this.groundY = new int[n];
        this.yLo = new int[n];
        this.yHi = new int[n];

        for (int i = 0; i < n; i++) {
            Beardifier.Rigid rigid = pieces.get(i);
            BoundingBox box = rigid.box();
            TerrainAdjustment adjustment = rigid.terrainAdjustment();
            int t = switch (adjustment) {
                case NONE -> T_NONE;
                case BURY -> T_BURY;
                case BEARD_THIN -> T_BEARD_THIN;
                case BEARD_BOX -> T_BEARD_BOX;
                case ENCAPSULATE -> T_ENCAPSULATE;
            };
            this.type[i] = t;
            this.minX[i] = box.minX();
            this.maxX[i] = box.maxX();
            this.minY[i] = box.minY();
            this.maxY[i] = box.maxY();
            this.minZ[i] = box.minZ();
            this.maxZ[i] = box.maxZ();
            int g = box.minY() + rigid.groundLevelDelta();
            this.groundY[i] = g;
            switch (t) {
                case T_BURY, T_BEARD_THIN -> {
                    // BURY: (dy/2)^2 >= 36 for |dy| >= 12. BEARD_THIN: kernel needs dy in [-12, 11].
                    this.yLo[i] = g - 12;
                    this.yHi[i] = g + 12;
                }
                case T_BEARD_BOX -> {
                    // dy = max(0, g - y, y - maxY) must be < 12.
                    this.yLo[i] = Math.min(g, box.maxY()) - 12;
                    this.yHi[i] = Math.max(g, box.maxY()) + 12;
                }
                case T_ENCAPSULATE -> {
                    // (dy/2)^2 >= 36 once dy >= 12; a wider margin is harmless.
                    this.yLo[i] = box.minY() - 24;
                    this.yHi[i] = box.maxY() + 24;
                }
                default -> {
                    this.yLo[i] = 1;
                    this.yHi[i] = 0;
                }
            }
        }

        int m = junctions.size();
        this.junctionCount = m;
        this.jx = new int[m];
        this.jy = new int[m];
        this.jz = new int[m];

        for (int i = 0; i < m; i++) {
            JigsawJunction junction = junctions.get(i);
            this.jx[i] = junction.getSourceX();
            this.jy[i] = junction.getSourceGroundY();
            this.jz[i] = junction.getSourceZ();
        }
    }
}
