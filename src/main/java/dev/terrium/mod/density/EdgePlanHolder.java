package dev.terrium.mod.density;

/**
 * Duck interface mixed into {@code InterpolatedFunction$Sampler}: that sampler's
 * {@link EdgeCache.Plan} (one per sampler, so per {@code RandomState}), shared by the fused
 * ({@link FusedTail#sampleInterpolatorInput}) and the non-fused corner-sample paths.
 */
public interface EdgePlanHolder {
    EdgeCache.Plan terrium$edgePlan();
}
