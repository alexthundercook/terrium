package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.BandState;
import dev.terrium.mod.density.VeinBound;
import dev.terrium.mod.density.YSlab;
import dev.terrium.mod.material.PrefillPool;
import dev.terrium.mod.material.RuleMasks;
import net.minecraft.SharedConstants;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialRules;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(OreVeinRule.class)
public abstract class OreVeinRuleMixin {
    @Shadow @Final private BlockState oreBlock;
    @Shadow @Final private BlockState rawOreBlock;
    @Shadow @Final private BlockState fillerBlock;
    @Shadow @Final private float rawOreChance;
    @Shadow @Final private DensityFunction density;
    @Shadow @Final private DensityFunction richness;
    @Shadow @Final private DensityFunction fillerGap;

    /**
     * @author terrium
     * @reason Same prefill order and evaluation; also records the Y layers where some vein density is positive.
     */
    @Overwrite
    public RuleEvaluator compile(final MaterialRuleContext context) {
        if (SharedConstants.DEBUG_DISABLE_ORE_VEINS) {
            return (var0, var1, var2x) -> null;
        }

        DensityVolume maskVolume = RuleMasks.maskVolume(context);
        if (SharedConstants.DEBUG_ORE_VEINS || maskVolume == null) {
            return this.terrium$vanillaCompile(context);
        }

        // Same as context.getDensitiesInChunk(this.density, true), keeping the buffer.
        DensityVolume expectedVolume = context.expectedVolume;
        DensitySampler.Bound densitySampler = context.densitySamplers.get(this.density);
        DensitySampler.Bound richnessBound = context.densitySamplers.get(this.richness);
        Object[] veinPlan = this.terrium$veinPlan(densitySampler.sampler(), richnessBound.sampler());
        if (veinPlan != null) {
            float proven = VeinBound.constantOver((VeinBound.Node)veinPlan[2], densitySampler.context(), expectedVolume);
            if (proven <= 0.0F) {
                return this.terrium$provenEmpty(context, expectedVolume, densitySampler, richnessBound, veinPlan, proven);
            }
        }

        DensityBuffer densityBuffer = PrefillPool.take(expectedVolume.size());
        // Caches reached from a Y slab get band-row partial cells while this compile prefills
        // (see YSlab.cachedRows); their values on the rows read are the full evaluation's.
        BandState rowBands = BandState.of(densitySampler.context());
        rowBands.rowCells++;
        boolean[] mask;
        DensityBuffer richnessBuffer;
        try {
            densitySampler.sampleVolume(densityBuffer, expectedVolume);
            mask = RuleMasks.positiveLayers(densityBuffer, expectedVolume);
            // Same as context.getDensitiesInChunk(this.richness, true), but the prefill covers only
            // the rows where some density is positive: richness is read only at blocks whose
            // density is > 0, and (outside the volume) through the same sampleValue fallback.
            // Cache side effects are those of the full prefill (see YSlab.sampleRows).
            richnessBuffer = PrefillPool.take(expectedVolume.size());
            YSlab.Info richnessInfo = this.terrium$richnessInfo(richnessBound.sampler());
            if (!YSlab.sampleRows(richnessInfo, richnessBound.sampler(), richnessBound.context(), richnessBuffer, expectedVolume, mask)) {
                richnessBound.sampleVolume(richnessBuffer, expectedVolume);
            }
        } finally {
            rowBands.rowCells--;
        }
        MaterialRules.DensityGetter richnessSampler = () -> {
            int index = expectedVolume.indexOfBlock(context.blockX(), context.blockY(), context.blockZ());
            return index == -1 ? richnessBound.sampleValue(context.blockX(), context.blockY(), context.blockZ()) : richnessBuffer.get(index);
        };
        MaterialRules.DensityGetter fillerGapSampler = context.getDensitiesInChunk(this.fillerGap, false);
        PositionalRandomFactory randomFactory = context.getOrCreateRandomFactory(Identifier.withDefaultNamespace("ore"));
        return new RuleMasks.OreRule(
            context,
            expectedVolume,
            densitySampler,
            densityBuffer,
            richnessSampler,
            fillerGapSampler,
            randomFactory,
            this.oreBlock,
            this.rawOreBlock,
            this.fillerBlock,
            this.rawOreChance,
            mask
        );
    }

    /**
     * A density proven to be the constant {@code proven <= 0} on the whole volume (see
     * {@link VeinBound}): the density buffer is vanilla's (every element equals {@code proven}),
     * the mask is all false, and no block of the volume gets past {@code density <= 0} in
     * {@code OreRule.tryApply}, so no random, richness or filler gap is read there. The cache
     * cells the density and richness prefills would fill are left pending for the volume
     * ({@link YSlab#deferCaches}); outside the volume the point path is vanilla's.
     */
    @Unique
    private RuleEvaluator terrium$provenEmpty(
        final MaterialRuleContext context,
        final DensityVolume expectedVolume,
        final DensitySampler.Bound densitySampler,
        final DensitySampler.Bound richnessBound,
        final Object[] veinPlan,
        final float proven
    ) {
        int size = expectedVolume.size();
        DensityBuffer densityBuffer = PrefillPool.take(size);
        java.util.Arrays.fill(densityBuffer.values, 0, size, proven);
        boolean[] mask = new boolean[expectedVolume.sizeY()];
        // vanilla's order: the density prefill, then the richness prefill
        YSlab.deferCaches(densitySampler.context(), (YSlab.Deferral[])veinPlan[3], expectedVolume);
        YSlab.deferCaches(richnessBound.context(), (YSlab.Deferral[])veinPlan[4], expectedVolume);
        MaterialRules.DensityGetter richnessSampler = () -> {
            int index = expectedVolume.indexOfBlock(context.blockX(), context.blockY(), context.blockZ());
            if (index != -1) {
                // unreachable: every density in the volume is <= 0
                throw new IllegalStateException("ore vein richness read in a proven-empty volume");
            }

            return richnessBound.sampleValue(context.blockX(), context.blockY(), context.blockZ());
        };
        MaterialRules.DensityGetter fillerGapSampler = context.getDensitiesInChunk(this.fillerGap, false);
        PositionalRandomFactory randomFactory = context.getOrCreateRandomFactory(Identifier.withDefaultNamespace("ore"));
        return new RuleMasks.OreRule(
            context,
            expectedVolume,
            densitySampler,
            densityBuffer,
            richnessSampler,
            fillerGapSampler,
            randomFactory,
            this.oreBlock,
            this.rawOreBlock,
            this.fillerBlock,
            this.rawOreChance,
            mask
        );
    }

    /** {density sampler, richness sampler, bound node, density deferral, richness deferral}, or null when the proof does not apply. */
    @Unique private volatile Object[] terrium$veinPlanCache;

    @Unique
    private Object @Nullable [] terrium$veinPlan(final DensitySampler density, final DensitySampler richness) {
        Object[] plan = this.terrium$veinPlanCache;
        if (plan != null && plan[0] == density && plan[1] == richness) {
            return plan[2] == null ? null : plan;
        }

        VeinBound.Node node = null;
        YSlab.Deferral[] densityDefer = YSlab.deferralPlan(density);
        YSlab.Deferral[] richnessDefer = YSlab.deferralPlan(richness);
        if (densityDefer != null && richnessDefer != null && YSlab.analyzeRoot(density).rowExact() && YSlab.analyzeRoot(richness).rowExact()) {
            node = VeinBound.compile(density);
        }

        plan = new Object[]{density, richness, node, densityDefer, richnessDefer};
        this.terrium$veinPlanCache = plan;
        return node == null ? null : plan;
    }

    @Unique private volatile Object[] terrium$richnessPlan;

    @Unique
    private YSlab.Info terrium$richnessInfo(final DensitySampler sampler) {
        Object[] plan = this.terrium$richnessPlan;
        if (plan != null && plan[0] == sampler) {
            return (YSlab.Info)plan[1];
        }

        YSlab.Info info = YSlab.analyzeRoot(sampler);
        this.terrium$richnessPlan = new Object[]{sampler, info};
        return info;
    }

    private RuleEvaluator terrium$vanillaCompile(final MaterialRuleContext context) {
        BlockState defaultState = SharedConstants.DEBUG_ORE_VEINS ? Blocks.AIR.defaultBlockState() : null;
        MaterialRules.DensityGetter densitySampler = context.getDensitiesInChunk(this.density, true);
        MaterialRules.DensityGetter richnessSampler = context.getDensitiesInChunk(this.richness, true);
        MaterialRules.DensityGetter fillerGapSampler = context.getDensitiesInChunk(this.fillerGap, false);
        PositionalRandomFactory randomFactory = context.getOrCreateRandomFactory(Identifier.withDefaultNamespace("ore"));
        BlockState fillerBlock = SharedConstants.DEBUG_ORE_VEINS ? Blocks.OAK_BUTTON.defaultBlockState() : this.fillerBlock;
        return (blockX, blockY, blockZ) -> {
            float density = densitySampler.get();
            if (density <= 0.0F) {
                return defaultState;
            } else {
                RandomSource random = randomFactory.at(blockX, blockY, blockZ);
                if (random.nextFloat() > density) {
                    return defaultState;
                } else {
                    float richness = richnessSampler.get();
                    if (random.nextFloat() < richness && fillerGapSampler.get() < 0.0F) {
                        return random.nextFloat() < this.rawOreChance ? this.rawOreBlock : this.oreBlock;
                    } else {
                        return fillerBlock;
                    }
                }
            }
        };
    }
}
