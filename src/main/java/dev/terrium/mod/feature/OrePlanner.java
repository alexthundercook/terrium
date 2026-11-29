package dev.terrium.mod.feature;

import dev.terrium.mod.region.ChunkBiomeLists;
import dev.terrium.mod.region.RegionChunks;
import dev.terrium.mod.region.RegionWriteZone;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.Xoroshiro128PlusPlus;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.jspecify.annotations.Nullable;

/**
 * Order-free ore placed features planned on the pool, applied on the FEATURES step.
 *
 * <p><b>Build</b> ({@link #build}, at the RETURN of {@code lambda$buildTerrain$0}, on the pool
 * thread that ran the chunk's terrain, inside that task). For every placed feature that
 * {@code applyBiomeDecoration} can run for the chunk (a superset: some biome of the 3x3 has it;
 * vanilla also drops the biomes its biome source does not list, which the plan need not do, since
 * an entry is used only when vanilla calls the feature with the entry's start state, see Apply),
 * that is exactly an {@code OreFeature} with the placement shape {@link OreAbove} accepts and an
 * order-free vein ({@link OreVein#orderFree}): a private {@code WorldgenRandom} over a
 * {@code XoroshiroRandomSource} is seeded as {@code applyBiomeDecoration} seeds its own
 * ({@code setDecorationSeed} of the region seed and the chunk origin, then
 * {@code setFeatureSeed(seed, index, step)}), the generator's 128-bit state is recorded, and the
 * attempts are run in {@code FeaturePlacer}'s depth-first order through the real modifier objects
 * (count, then per copy in-square, height range, the biome filter's {@code shouldPlace}); where the
 * filter passes, {@code OreFeature.place}'s three draws and box ({@link OreVein#placeDraws}), the
 * probe answer <i>predicted</i> from the chunk's own {@code OCEAN_FLOOR_WG} columns, and where
 * predicted true the vein's {@code size} draws, dedup and union rows ({@link OreVein#planVein},
 * the same code the live path runs). A vein that fails {@code fitsRows}, or whose box is wider than 32, drops the feature.
 *
 * <p><b>Apply</b> ({@link #tryApply}, at the HEAD of {@code placeWithBiomeCheck}, after
 * {@link OreAbove#skip}). Used only when the live random is exactly a {@code WorldgenRandom} over a
 * {@code XoroshiroRandomSource} whose 128-bit state equals the recorded start state and has no
 * pending gaussian (so its stream is the plan random's), the level is a {@code WorldGenRegion}
 * whose nine chunks are plain chunks with an {@code OCEAN_FLOOR_WG} map (so the probe reads only
 * those maps, which ore writes never touch: vanilla's ore writes go to the bare section), and every
 * attempt's real filter answer and, where it passed, the real probe answer equal the plan's, and
 * every planned vein's chunk range passes the write-zone test. All checks are made before the first
 * write; neither biomes nor heightmaps change under ore writes, so this equals vanilla's
 * interleaving. Then the veins are applied in attempt order with the per-section apply {@code OreVein.doPlace} uses for an order-free vein. The live
 * random is not advanced: {@code applyBiomeDecoration} reseeds it before its next use, and the
 * result is ignored there (the {@link OreAbove} argument).
 */
public final class OrePlanner {
    private OrePlanner() {}

    /** The candidate placed features of one generator: (step, index, feature). */
    private static final class Candidates {
        final ChunkGenerator generator;
        final List<FeatureSorter.StepFeatureData> list;
        final int[] steps;
        final int[] indices;
        final PlacedFeature[] features;

        Candidates(final ChunkGenerator generator, final List<FeatureSorter.StepFeatureData> list, final int[] steps, final int[] indices,
            final PlacedFeature[] features) {
            this.generator = generator;
            this.list = list;
            this.steps = steps;
            this.indices = indices;
            this.features = features;
        }
    }

    private static volatile @Nullable Candidates candidates;

    private static Candidates candidates(final ChunkGenerator generator) {
        List<FeatureSorter.StepFeatureData> list = generator.featuresPerStep.get();
        Candidates c = candidates;
        if (c != null && c.generator == generator && c.list == list) {
            return c;
        }
        ArrayList<int[]> found = new ArrayList<>();
        ArrayList<PlacedFeature> features = new ArrayList<>();
        for (int step = 0; step < list.size(); step++) {
            List<PlacedFeature> stepFeatures = list.get(step).features();
            for (int index = 0; index < stepFeatures.size(); index++) {
                PlacedFeature pf = stepFeatures.get(index);
                if (plannable(pf)) {
                    found.add(new int[] {step, index});
                    features.add(pf);
                }
            }
        }
        int n = found.size();
        int[] steps = new int[n];
        int[] indices = new int[n];
        for (int i = 0; i < n; i++) {
            steps[i] = found.get(i)[0];
            indices[i] = found.get(i)[1];
        }
        c = new Candidates(generator, list, steps, indices, features.toArray(new PlacedFeature[0]));
        candidates = c;
        return c;
    }

    private static boolean plannable(final PlacedFeature pf) {
        if (pf.feature().value().getClass() != OreFeature.class || !OreAbove.shaped(pf)) {
            return false;
        }
        OreFeature f = (OreFeature) pf.feature().value();
        return OreVein.orderFree(((OreFeatureAccess) f).terrium$orePlan(), f.discardChanceOnAirExposure());
    }

    // ------------------------------------------------------------------------------------
    // build (pool side)
    // ------------------------------------------------------------------------------------

    public static void build(final ChunkGenerator generator, final ChunkAccess chunk, final @Nullable WorldGenRegion region) {
        if (region == null || chunk.getClass() != ProtoChunk.class || SharedConstants.DEBUG_FEATURE_COUNT) {
            return;
        }
        RegionChunks rc = (RegionChunks) region;
        int cx = chunk.getPos().x();
        int cz = chunk.getPos().z();
        if (rc.terrium$centerChunkX() != cx || rc.terrium$centerChunkZ() != cz) {
            return;
        }
        ArrayList<Holder<Biome>> biomes = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess c = rc.terrium$visibleChunk(cx + dx, cz + dz, ChunkStatus.BIOMES);
                if (c == null || !ChunkBiomeLists.usable(c)) {
                    return;
                }
                for (Holder<Biome> biome : ChunkBiomeLists.of(c)) {
                    if (!biomes.contains(biome)) {
                        biomes.add(biome);
                    }
                }
            }
        }

        Candidates cands = candidates(generator);
        ArrayList<OreChunkPlan.Entry> entries = null;
        WorldgenRandom random = null;
        long decorationSeed = 0L;
        BlockPos origin = null;
        for (int i = 0; i < cands.features.length; i++) {
            PlacedFeature pf = cands.features[i];
            boolean present = false;
            for (int k = 0; k < biomes.size() && !present; k++) {
                present = generator.getBiomeGenerationSettings(biomes.get(k)).hasFeature(pf);
            }
            if (!present) {
                continue;
            }
            if (random == null) {
                random = new WorldgenRandom(new XoroshiroRandomSource(0L));
                // applyBiomeDecoration: origin = SectionPos.of(centerPos, level.getMinSectionY()).origin()
                origin = new BlockPos(cx << 4, region.getMinSectionY() << 4, cz << 4);
                decorationSeed = random.setDecorationSeed(region.getSeed(), origin.getX(), origin.getZ());
                entries = new ArrayList<>();
            }
            OreChunkPlan.Entry e = planFeature(generator, region, chunk, pf, random, decorationSeed, cands.indices[i], cands.steps[i], origin);
            if (e != null) {
                entries.add(e);
            }
        }
        if (entries != null && !entries.isEmpty()) {
            ((OrePlanHolder) chunk).terrium$setOrePlan(new OreChunkPlan(entries.toArray(new OreChunkPlan.Entry[0])));
        }
    }

    /** One BlockPos sink for modifiers that emit exactly one position. */
    private static final class One {
        @Nullable BlockPos pos;
        int count;

        void accept(final BlockPos p) {
            this.pos = p;
            this.count++;
        }
    }

    private static OreChunkPlan.@Nullable Entry planFeature(
        final ChunkGenerator generator,
        final WorldGenRegion region,
        final ChunkAccess chunk,
        final PlacedFeature pf,
        final WorldgenRandom random,
        final long decorationSeed,
        final int index,
        final int step,
        final BlockPos origin
    ) {
        random.setFeatureSeed(decorationSeed, index, step);
        ((LegacyRandomSource) random).gaussianSource.reset();
        Xoroshiro128PlusPlus g = ((XoroshiroRandomSource) random.randomSource).randomNumberGenerator;
        long lo = g.seedLo;
        long hi = g.seedHi;

        PlacementContext context = new PlacementContext(region, generator, Optional.of(pf));
        List<PlacementModifier> placement = pf.placement();
        OreFeature f = (OreFeature) pf.feature().value();
        int size = f.size();
        ArrayList<BlockPos> copies = new ArrayList<>();
        placement.get(0).modify(context, random, origin, copies::add);
        int n = copies.size();
        int[] pos = new int[n * 3];
        boolean[] b = new boolean[n];
        boolean[] p = new boolean[n];
        int[] box = new int[n * 4];
        OreVein.PlannedVein[] veins = new OreVein.PlannedVein[n];
        One one = new One();
        OreVein vein = OreVein.get();
        PlacementModifier square = placement.get(1);
        PlacementModifier height = placement.get(2);
        PlacementFilter filter = (PlacementFilter) placement.get(3);
        for (int k = 0; k < n; k++) {
            one.count = 0;
            square.modify(context, random, copies.get(k), one::accept);
            if (one.count != 1) {
                return null;
            }
            BlockPos sq = one.pos;
            one.count = 0;
            height.modify(context, random, sq, one::accept);
            if (one.count != 1) {
                return null;
            }
            BlockPos at = one.pos;
            pos[k * 3] = at.getX();
            pos[k * 3 + 1] = at.getY();
            pos[k * 3 + 2] = at.getZ();
            boolean pass = filter.shouldPlace(context, random, at);
            b[k] = pass;
            if (pass) {
                vein.placeDraws(size, random, at);
                box[k * 4] = vein.gxStart;
                box[k * 4 + 1] = vein.gyStart;
                box[k * 4 + 2] = vein.gzStart;
                box[k * 4 + 3] = vein.gSizeXZ;
                boolean predicted = OreVein.predictProbe(chunk, vein.gxStart, vein.gyStart, vein.gzStart, vein.gSizeXZ);
                p[k] = predicted;
                if (predicted) {
                    OreVein.PlannedVein v = vein.planVein(size, random, region);
                    if (v == null) {
                        return null;
                    }
                    veins[k] = v;
                }
            }
        }
        return new OreChunkPlan.Entry(pf, lo, hi, n, pos, b, p, box, veins);
    }

    // ------------------------------------------------------------------------------------
    // apply (FEATURES side)
    // ------------------------------------------------------------------------------------

    /** The chunk's plan, taken off the chunk by its one FEATURES step, or null. */
    public static @Nullable OreChunkPlan planOf(final WorldGenLevel level) {
        if (level.getClass() != WorldGenRegion.class) {
            return null;
        }
        RegionChunks rc = (RegionChunks) level;
        ChunkAccess center = rc.terrium$visibleChunk(rc.terrium$centerChunkX(), rc.terrium$centerChunkZ(), ChunkStatus.EMPTY);
        if (center == null || center.getClass() != ProtoChunk.class) {
            return null;
        }
        return ((OrePlanHolder) center).terrium$takeOrePlan();
    }

    /**
     * Applies {@code feature} from {@code plan} when every check of the class comment holds;
     * returns the result {@code placeWithBiomeCheck} would return, or null (nothing written, nothing
     * drawn) to run the placed feature through {@code FeaturePlacer} and {@code OreFeature.place}.
     */
    public static @Nullable Boolean tryApply(
        final OreChunkPlan plan, final WorldGenLevel level, final ChunkGenerator generator, final PlacedFeature feature, final RandomSource random
    ) {
        if (random.getClass() != WorldgenRandom.class || level.getClass() != WorldGenRegion.class || SharedConstants.DEBUG_FEATURE_COUNT) {
            return null;
        }
        WorldgenRandom wr = (WorldgenRandom) random;
        if (wr.randomSource.getClass() != XoroshiroRandomSource.class || ((LegacyRandomSource) wr).gaussianSource.haveNextNextGaussian) {
            return null;
        }
        Xoroshiro128PlusPlus g = ((XoroshiroRandomSource) wr.randomSource).randomNumberGenerator;
        OreChunkPlan.Entry e = plan.find(feature, g.seedLo, g.seedHi);
        if (e == null) {
            return null;
        }
        WorldGenRegion region = (WorldGenRegion) level;
        RegionChunks rc = (RegionChunks) level;
        int cx = rc.terrium$centerChunkX();
        int cz = rc.terrium$centerChunkZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess c = rc.terrium$visibleChunk(cx + dx, cz + dz, ChunkStatus.EMPTY);
                if (c == null) {
                    return null;
                }
                Class<?> cl = c.getClass();
                if (cl != ProtoChunk.class && cl != LevelChunk.class || c.heightmaps.get(Heightmap.Types.OCEAN_FLOOR_WG) == null) {
                    return null;
                }
            }
        }
        PlacementContext context = new PlacementContext(level, generator, Optional.of(feature));
        PlacementFilter filter = (PlacementFilter) feature.placement().get(3);
        OreVein vein = OreVein.get();
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        RegionWriteZone zone = (RegionWriteZone) level;
        int n = e.n;
        int[] pos = e.pos;
        int[] box = e.box;
        for (int k = 0; k < n; k++) {
            at.set(pos[k * 3], pos[k * 3 + 1], pos[k * 3 + 2]);
            boolean pass = filter.shouldPlace(context, random, at);
            if (pass != e.b[k]) {
                return null;
            }
            if (pass) {
                int xStart = box[k * 4];
                int zStart = box[k * 4 + 2];
                int sizeXZ = box[k * 4 + 3];
                boolean probe = vein.probe(level, xStart, box[k * 4 + 1], zStart, sizeXZ);
                if (probe != e.p[k]) {
                    return null;
                }
                if (probe && !zone.terrium$canWriteAll(xStart >> 4, zStart >> 4, (xStart + sizeXZ - 1) >> 4, (zStart + sizeXZ - 1) >> 4)) {
                    return null;
                }
            }
        }
        OreFeature f = (OreFeature) feature.feature().value();
        OrePlan orePlan = ((OreFeatureAccess) f).terrium$orePlan();
        float discard = f.discardChanceOnAirExposure();
        boolean placedAny = false;
        for (int k = 0; k < n; k++) {
            OreVein.PlannedVein v = e.veins[k];
            if (v != null) {
                placedAny |= vein.applyPlanned(orePlan, discard, region, random, v);
            }
        }
        return placedAny;
    }
}
