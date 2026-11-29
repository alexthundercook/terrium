package dev.terrium.mod.config;

import dev.terrium.mod.config.TerriumConfig.Group;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Applies each of this mod's mixins only while a {@link Group} that uses it is switched on
 * ({@link TerriumConfig}). A mixin not applied leaves its target exactly as vanilla's code, so
 * any set of switches generates vanilla's world.
 *
 * <p>Every mixin of the Mixin config is in one table below, by its name relative to the config's
 * package; a mixin missing from it fails the start rather than default to a group. Most belong to
 * one group. A mixin several groups' code relies on (a duck interface they cast to, or state they
 * read) applies while any of them is on:
 * <ul>
 *   <li>{@code feature.HeightmapBoundMixin}: the terrain fill raises the bound of the heightmaps it
 *       writes, ores and features read it;</li>
 *   <li>{@code feature.HolderReferenceTagEpochMixin}: invalidates the caches of tag verdicts that
 *       the terrain heightmaps, the surface pass and features keep.</li>
 * </ul>
 * Groups that require another ({@link Group#requires}) are switched off with it by
 * {@link TerriumConfig}, so no group runs without the mixins its code casts to.
 */
public final class TerriumMixinPlugin implements IMixinConfigPlugin {
    private static final Map<String, Set<Group>> GROUPS = table();

    private String mixinPackage = "";

    @Override
    public void onLoad(final String mixinPackage) {
        this.mixinPackage = mixinPackage.endsWith(".") ? mixinPackage : mixinPackage + ".";
        // reads (or writes) the file now, before any target class loads
        TerriumConfig.enabled();
    }

    @Override
    public @Nullable String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(final String targetClassName, final String mixinClassName) {
        String name = mixinClassName.startsWith(this.mixinPackage)
            ? mixinClassName.substring(this.mixinPackage.length())
            : mixinClassName;
        Set<Group> groups = GROUPS.get(name);
        if (groups == null) {
            throw new IllegalStateException("terrium: mixin " + mixinClassName + " has no switch group in TerriumMixinPlugin");
        }
        for (Group group : groups) {
            if (TerriumConfig.on(group)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void acceptTargets(final Set<String> myTargets, final Set<String> otherTargets) {
    }

    @Override
    public @Nullable List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(final String targetClassName, final ClassNode targetClass, final String mixinClassName, final IMixinInfo mixinInfo) {
    }

    @Override
    public void postApply(final String targetClassName, final ClassNode targetClass, final String mixinClassName, final IMixinInfo mixinInfo) {
    }

    private static Map<String, Set<Group>> table() {
        Map<String, Set<Group>> table = new HashMap<>();
        put(table, EnumSet.of(Group.TERRAIN),
            "aquifer.AquiferCapAccessor", "aquifer.FindTopSurfaceSamplerMixin", "aquifer.NoiseBasedAquiferMixin",
            "carver.CarverConfinedRandomMixin", "carver.CarvingMaskApplyMixin",
            "chunk.BlockStateHeightmapFlagMixin", "chunk.HeightmapPredicateMixin", "chunk.HeightmapPrimeMixin",
            "chunk.NoiseBasedChunkGeneratorMixin", "chunk.PalettedContainerMixin", "chunk.TerrainMaterializeMixin",
            "density.BeardifierMixin", "density.CachingDensitySamplerMixin", "density.CubicSplineMultipointMixin",
            "density.DensityBufferPoolMixin", "density.DensityFunctionCompilerMixin", "density.EdgeCachingSamplerMixin",
            "density.EdgeContextBoundMixin", "density.EdgeSamplerContextMixin", "density.InterpolatedSamplerMixin",
            "density.IntervalSelectSamplerMixin", "density.LerpConstFirstSamplerMixin", "density.LerpSamplerMixin",
            "density.NoiseChunkCellReleaseMixin", "density.NoiseFunctionSamplerMixin",
            "density.NoiseFunctionShiftedXyzSamplerMixin", "density.NoiseFunctionShiftedXzSamplerMixin",
            "density.OreVeinRuleMixin", "density.RangeChoiceSamplerMixin", "density.SamplerContextMixin",
            "density.ShiftBSamplerMixin");
        put(table, EnumSet.of(Group.NOISE),
            "noise.NoiseStackPerlinMixin", "noise.PerlinNoiseMixin", "noise.PerlinNoisePointMixin",
            "noise.SmearedPerlinNoiseMixin");
        put(table, EnumSet.of(Group.BIOMES),
            "climate.ChunkGeneratorResolverScopeMixin", "climate.ClimateParameterListMixin",
            "climate.MultiNoiseBiomeSourceMixin");
        put(table, EnumSet.of(Group.SURFACE),
            "material.ConditionRuleMixin", "material.MaterialRuleContextHorizonMixin",
            "material.MaterialSystemDepthRandomMixin", "material.MaterialSystemMixin",
            "material.MaterialSystemPrefillScopeMixin", "material.SequenceRuleMixin",
            "material.VerticalGradientRandomMixin");
        put(table, EnumSet.of(Group.REGION),
            "region.BiomeFilterMixin", "region.BiomeManagerMixin", "region.BlockStatePoiFlagMixin",
            "region.ChunkAccessBiomeMirrorMixin", "region.ChunkGeneratorBiomeListMixin",
            "region.ProtoChunkBiomeListMixin", "region.ProtoChunkCellsMixin", "region.ProtoChunkMixin",
            "region.WorldGenRegionMixin", "region.WorldGenRegionPoiMixin", "region.WorldGenRegionPresenceMixin",
            "region.WorldGenRegionWriteZoneMixin");
        put(table, EnumSet.of(Group.FEATURES),
            "feature.BiomeGenerationSettingsMixin", "feature.ChunkSkyLightSourcesMixin",
            "feature.EnvironmentScanPlacementMixin", "feature.FeaturePlacerMixin", "feature.GeodeFeatureMixin",
            "feature.NoiseBasedChunkGeneratorOrePlanMixin", "feature.OreFeatureMixin",
            "feature.ProtoChunkOrePlanMixin", "feature.SnowAndFreezeFeatureMixin");
        put(table, EnumSet.of(Group.LIGHTING),
            "light.BlockLightEngineMixin", "light.ChunkAccessLightSourcesMixin",
            "light.LayerLightSectionStorageMixin", "light.LightEngineMixin", "light.SkyLightEngineMixin");
        put(table, EnumSet.of(Group.SAVE),
            "io.RegionFileVersionDeflateMixin", "chunk.LongArrayTagWriteMixin", "chunk.PalettedContainerCountMixin",
            "chunk.PalettedContainerPackMixin", "chunk.SerializableChunkDataBlockStatesMixin",
            "chunk.SerializableChunkDataCodecsMixin");
        put(table, EnumSet.of(Group.SCHEDULING),
            "sched.ChunkMapSchedTagMixin", "sched.ChunkMapUnloadPacingMixin", "sched.ChunkTaskDispatcherScheduleMixin",
            "sched.ChunkTaskDispatcherTagMixin", "sched.ConsecutiveExecutorDrainMixin",
            "sched.DistanceManagerThrottleMixin", "sched.TicketDispatcherTagMixin", "sched.TicketExecutorDrainMixin");
        put(table, EnumSet.of(Group.TERRAIN, Group.FEATURES), "feature.HeightmapBoundMixin");
        put(table, EnumSet.of(Group.TERRAIN, Group.SURFACE, Group.FEATURES), "feature.HolderReferenceTagEpochMixin");
        return Map.copyOf(table);
    }

    private static void put(final Map<String, Set<Group>> table, final Set<Group> groups, final String... mixins) {
        for (String mixin : mixins) {
            if (table.put(mixin, Set.copyOf(groups)) != null) {
                throw new IllegalStateException("terrium: mixin " + mixin + " is in two rows of TerriumMixinPlugin");
            }
        }
    }
}
