package dev.terrium.mod.feature;

import dev.terrium.mod.region.BiomePresence;
import dev.terrium.mod.region.RegionChunks;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.OffsetPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * Drop of a hopeless {@code EnvironmentScanPlacement.modify} call: one whose every possible output
 * is rejected by the feature's {@code BiomeFilter} before anything else can see it.
 *
 * <p>Plan (per placed feature, by exact class): the scan occurs once in the placement list, and
 * the modifiers after it up to the first {@code BiomeFilter} are only {@code OffsetPlacement}s
 * whose three providers are {@code ConstantInt} (no draws; each output is one fixed shift).
 * The scan draws nothing and writes nothing (its block predicates take no random), and its output
 * is the origin column moved {@code k} steps along a vertical direction, {@code 0 <= k <=
 * maxSteps}. So every position the filter can be asked about lies in the column
 * {@code (x + dx, z + dz)} at Y in {@code [ylo + dy, yhi + dy]}; when no corner cell of any of
 * those positions has the feature ({@link BiomePresence}), the filter is false for all of them,
 * nothing after it runs, and nothing before it draws: the scan may as well output nothing.
 */
public final class ScanDrop {
    private static final ThreadLocal<FeaturePlans<ScanDrop>> PLANS = ThreadLocal.withInitial(FeaturePlans::new);
    private static final ScanDrop NONE = new ScanDrop(null, 0, 0, 0);

    private final EnvironmentScanPlacement scan;
    private final int dx;
    private final int dy;
    private final int dz;

    private ScanDrop(final EnvironmentScanPlacement scan, final int dx, final int dy, final int dz) {
        this.scan = scan;
        this.dx = dx;
        this.dy = dy;
        this.dz = dz;
    }

    public static boolean hopeless(final EnvironmentScanPlacement scan, final PlacementContext context, final BlockPos origin) {
        Optional<PlacedFeature> top = context.topFeature();
        if (top.isEmpty()) {
            return false;
        }
        WorldGenLevel level = context.getLevel();
        if (level.getClass() != WorldGenRegion.class) {
            return false;
        }
        PlacedFeature feature = top.get();
        Reference2ObjectOpenHashMap<PlacedFeature, ScanDrop> plans = PLANS.get().current();
        ScanDrop plan = plans.get(feature);
        if (plan == null) {
            plan = compile(feature);
            plans.put(feature, plan);
        }
        if (plan.scan != scan) {
            return false;
        }
        Direction dir = scan.directionOfSearch();
        if (dir.getStepX() != 0 || dir.getStepZ() != 0) {
            return false;
        }
        int steps = scan.maxSteps();
        if (steps < 0) {
            return false;
        }
        int y0 = origin.getY();
        int y1 = y0 + dir.getStepY() * steps;
        int ylo = Math.min(y0, y1) + plan.dy;
        int yhi = Math.max(y0, y1) + plan.dy;
        int px = (origin.getX() + plan.dx - 2) >> 2;
        int pz = (origin.getZ() + plan.dz - 2) >> 2;
        return BiomePresence.noneHave((RegionChunks) level, context.generator(), feature, px, pz, (ylo - 2) >> 2, ((yhi - 2) >> 2) + 1);
    }

    private static ScanDrop compile(final PlacedFeature feature) {
        List<PlacementModifier> placement = feature.placement();
        int at = -1;
        for (int i = 0; i < placement.size(); i++) {
            if (placement.get(i) instanceof EnvironmentScanPlacement) {
                if (at >= 0 || placement.get(i).getClass() != EnvironmentScanPlacement.class) {
                    return NONE;
                }
                at = i;
            }
        }
        if (at < 0) {
            return NONE;
        }
        long dx = 0;
        long dy = 0;
        long dz = 0;
        for (int i = at + 1; i < placement.size(); i++) {
            PlacementModifier m = placement.get(i);
            Class<?> c = m.getClass();
            if (c == BiomeFilter.class) {
                if (Math.abs(dx) > 1 << 20 || Math.abs(dy) > 1 << 20 || Math.abs(dz) > 1 << 20) {
                    return NONE;
                }
                return new ScanDrop((EnvironmentScanPlacement) placement.get(at), (int) dx, (int) dy, (int) dz);
            }
            if (c != OffsetPlacement.class) {
                return NONE;
            }
            OffsetPlacement o = (OffsetPlacement) m;
            if (o.x().getClass() != ConstantInt.class || o.y().getClass() != ConstantInt.class || o.z().getClass() != ConstantInt.class) {
                return NONE;
            }
            dx += ((ConstantInt) o.x()).value();
            dy += ((ConstantInt) o.y()).value();
            dz += ((ConstantInt) o.z()).value();
        }
        return NONE;
    }
}
