package dev.terrium.mod.density;

/**
 * Duck interface mixed into {@code CachingDensitySampler}: the cache's band-row plan
 * ({@code YSlab.rowPlan}), a pure function of the sampler, held on the sampler so it lives
 * exactly as long as the sampler does.
 */
public interface RowPlanHolder {
    /** The plan, or null before the first {@code YSlab.rowPlan} call on this sampler. */
    Object[] terrium$rowPlan();

    void terrium$setRowPlan(Object[] plan);
}
