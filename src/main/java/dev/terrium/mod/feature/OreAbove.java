package dev.terrium.mod.feature;

import dev.terrium.mod.region.RegionChunks;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import java.util.List;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.Mth;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.TrapezoidHeight;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.jspecify.annotations.Nullable;

/**
 * {@code FeaturePlacer.placeWithBiomeCheck} of an ore feature wholly above the terrain bound.
 *
 * <p>Plan (per placed feature, by exact class): the feature is an {@code OreFeature}, the
 * placement is exactly {@code CountPlacement, InSquarePlacement, HeightRangePlacement,
 * BiomeFilter}, and the height provider is a {@code UniformHeight} or {@code TrapezoidHeight}.
 * Both sample {@code y >= min} when the resolved {@code min <= max} (else they warn: not skipped).
 * Every attempt that reaches {@code OreFeature.place} (terrium's overwrite) makes its three draws,
 * then the probe with {@code yStart = y - 2 - maxRadius} over the box
 * {@code [x - ceil(size/8) - maxRadius, + sizeXZ]}, inside the 3x3 when
 * {@code ceil(size/8) + maxRadius <= 16}; the probe is false without reading a column when
 * {@code yStart} is above {@code terrium$upperBound()} of the {@code OCEAN_FLOOR_WG} map of every
 * chunk the box touches (each a plain ProtoChunk or LevelChunk with the map). So when
 * {@code min - 2 - maxRadius} exceeds the bound of all nine chunks, every attempt returns false
 * having written nothing; the modifiers and the filter draw from the decoration random only,
 * which {@code applyBiomeDecoration} reseeds before the next placed feature and whose state is
 * otherwise unused, and the result of {@code placeWithBiomeCheck} is ignored there (it would be
 * false). Skipping the call is then exact.
 */
public final class OreAbove {
    private static final ThreadLocal<FeaturePlans<OreAbove>> PLANS = ThreadLocal.withInitial(FeaturePlans::new);
    private static final OreAbove NONE = new OreAbove(null, null, 0);

    private final @Nullable VerticalAnchor min;
    private final @Nullable VerticalAnchor max;
    private final int maxRadius;
    // resolved anchors for one (generator, minY, height)
    private @Nullable ChunkGenerator resolvedFor;
    private int resolvedMinY;
    private int resolvedHeight;
    private int resolvedMin;
    private int resolvedMax;

    private OreAbove(final @Nullable VerticalAnchor min, final @Nullable VerticalAnchor max, final int maxRadius) {
        this.min = min;
        this.max = max;
        this.maxRadius = maxRadius;
    }

    public static boolean skip(final WorldGenLevel level, final ChunkGenerator generator, final PlacedFeature feature) {
        if (level.getClass() != WorldGenRegion.class || SharedConstants.DEBUG_FEATURE_COUNT) {
            return false;
        }
        Reference2ObjectOpenHashMap<PlacedFeature, OreAbove> plans = PLANS.get().current();
        OreAbove plan = plans.get(feature);
        if (plan == null) {
            plan = compile(feature);
            plans.put(feature, plan);
        }
        if (plan == NONE) {
            return false;
        }
        int minY = level.getMinY();
        int height = level.getHeight();
        if (plan.resolvedFor != generator || plan.resolvedMinY != minY || plan.resolvedHeight != height) {
            PlacementContext context = new PlacementContext(level, generator, Optional.of(feature));
            plan.resolvedMin = plan.min.resolveY(context);
            plan.resolvedMax = plan.max.resolveY(context);
            plan.resolvedFor = generator;
            plan.resolvedMinY = minY;
            plan.resolvedHeight = height;
        }
        if (plan.resolvedMin > plan.resolvedMax) {
            return false;
        }
        long yStartMin = (long) plan.resolvedMin - 2 - plan.maxRadius;
        RegionChunks region = (RegionChunks) level;
        int cx = region.terrium$centerChunkX();
        int cz = region.terrium$centerChunkZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess chunk = region.terrium$visibleChunk(cx + dx, cz + dz, ChunkStatus.EMPTY);
                if (chunk == null) {
                    return false;
                }
                Class<?> c = chunk.getClass();
                if (c != ProtoChunk.class && c != LevelChunk.class) {
                    return false;
                }
                Heightmap map = chunk.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG);
                if (map == null || yStartMin <= ((HeightBound) map).terrium$upperBound()) {
                    return false;
                }
            }
        }
        return true;
    }

    /** True when the placed feature has the shape {@link #compile} accepts (any thread). */
    public static boolean shaped(final PlacedFeature feature) {
        Reference2ObjectOpenHashMap<PlacedFeature, OreAbove> plans = PLANS.get().current();
        OreAbove plan = plans.get(feature);
        if (plan == null) {
            plan = compile(feature);
            plans.put(feature, plan);
        }
        return plan != NONE;
    }

    private static OreAbove compile(final PlacedFeature feature) {
        Feature f = feature.feature().value();
        if (f.getClass() != OreFeature.class) {
            return NONE;
        }
        List<PlacementModifier> p = feature.placement();
        if (p.size() != 4 || p.get(0).getClass() != CountPlacement.class || p.get(1).getClass() != InSquarePlacement.class
            || p.get(2).getClass() != HeightRangePlacement.class || p.get(3).getClass() != BiomeFilter.class) {
            return NONE;
        }
        HeightProvider h = ((HeightRangePlacement) p.get(2)).height();
        VerticalAnchor min;
        VerticalAnchor max;
        if (h.getClass() == UniformHeight.class) {
            min = ((UniformHeight) h).minInclusive;
            max = ((UniformHeight) h).maxInclusive;
        } else if (h.getClass() == TrapezoidHeight.class) {
            min = ((TrapezoidHeight) h).minInclusive;
            max = ((TrapezoidHeight) h).maxInclusive;
        } else {
            return NONE;
        }
        if (min == null || max == null) {
            return NONE;
        }
        int size = ((OreFeature) f).size;
        // OreFeatureMixin.place: spreadXY = size / 8F, maxRadius = ceil((size / 16F * 2F + 1F) / 2F)
        float spreadXY = size / 8.0F;
        int maxRadius = Mth.ceil((size / 16.0F * 2.0F + 1.0F) / 2.0F);
        long reach = (long) Mth.ceil(spreadXY) + maxRadius;
        if (size < 0 || reach < 0 || reach > 16) {
            return NONE;
        }
        return new OreAbove(min, max, maxRadius);
    }
}
