package dev.terrium.mod.density;

import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;

/**
 * Y-row slab evaluation of {@code range_choice} samplers whose selector depends on Y only.
 *
 * <p>Vanilla's volume path of {@code RangeChoiceFunction$Sampler} evaluates both branches
 * over the whole volume and then picks per element. When the selector is a pure function of
 * Y (a y gradient, constants and arithmetic on them, an XZ slice), the choice is the same for
 * a whole Y row, so each branch only has to be evaluated on the rows that select it.
 *
 * <p>Exactness. A branch is evaluated on a row subset (a sub-volume with the same X/Z extent)
 * only if its whole sampler tree is "row-exact": every node is element-wise (arithmetic,
 * clamp, noise, gradients, constants, nested range choices) so each output element is the same
 * function of its own coordinates whatever the volume, or is a cache. Caches are the only state:
 * a cache reached with a sub-volume is filled with exactly the volume vanilla would have passed
 * there (see {@link #cachedRows}), so cache cells, their volumes and every later
 * {@code sampleValueCached} read are as in vanilla. A branch that selects no row is not
 * evaluated, but its caches are still filled, in vanilla's evaluation order. Anything not on
 * the whitelist (interpolation, splines, blending, beardifier, context-bound or modded samplers)
 * makes the branch non-row-exact, and it is evaluated over the full volume as in vanilla.
 */
public final class YSlab {
    private static final String P = "net.minecraft.world.level.levelgen.densityfunction.";

    /** Element-wise nodes whose DensitySampler components are evaluated in component order. */
    private static final Set<String> ELEMENTWISE = Set.of(
        P + "op.BinaryFunction$AddSampler",
        P + "op.BinaryFunction$ConstAddSampler",
        P + "op.BinaryFunction$ConstDivSampler",
        P + "op.BinaryFunction$ConstMaxSampler",
        P + "op.BinaryFunction$ConstMinSampler",
        P + "op.BinaryFunction$ConstMulSampler",
        P + "op.BinaryFunction$ConstSubSampler",
        P + "op.BinaryFunction$DivSampler",
        P + "op.BinaryFunction$MaxSampler",
        P + "op.BinaryFunction$MinSampler",
        P + "op.BinaryFunction$MulSampler",
        P + "op.BinaryFunction$SubSampler",
        P + "op.UnaryFunction$AbsSampler",
        P + "op.UnaryFunction$CubeSampler",
        P + "op.UnaryFunction$LeakyReLUSampler",
        P + "op.UnaryFunction$LogSampler",
        P + "op.UnaryFunction$NegateSampler",
        P + "op.UnaryFunction$ReciprocalSampler",
        P + "op.UnaryFunction$SignSampler",
        P + "op.UnaryFunction$SqrtSampler",
        P + "op.UnaryFunction$SquareSampler",
        P + "op.UnaryFunction$SqueezeSampler",
        P + "op.ClampFunction$Sampler",
        P + "op.RangeChoiceFunction$ConstSampler"
    );
    private static final String RANGE_CHOICE = P + "op.RangeChoiceFunction$Sampler";
    private static final Set<String> GRADIENTS = Set.of(
        P + "generator.GradientFunction$ClampedSampler",
        P + "generator.GradientFunction$RepeatSampler",
        P + "generator.GradientFunction$MirroredRepeatSampler"
    );
    private static final String NOISE = P + "generator.NoiseFunction$Sampler";
    private static final Set<String> SHIFTED_NOISE = Set.of(P + "generator.NoiseFunction$ShiftedXyzSampler", P + "generator.NoiseFunction$ShiftedXzSampler");
    private static final String SLICE_XZ = P + "op.SliceFunction$XzSampler";
    private static final Set<String> SLICES = Set.of(
        P + "op.SliceFunction$XSampler", P + "op.SliceFunction$YSampler", P + "op.SliceFunction$ZSampler", SLICE_XZ
    );

    private static final ClassValue<Method[]> SAMPLER_COMPONENTS = new ClassValue<>() {
        @Override
        protected Method[] computeValue(final Class<?> type) {
            if (!type.isRecord()) {
                return null;
            }

            List<Method> out = new ArrayList<>();
            for (RecordComponent component : type.getRecordComponents()) {
                if (DensitySampler.class.isAssignableFrom(component.getType())) {
                    Method accessor = component.getAccessor();
                    accessor.setAccessible(true);
                    out.add(accessor);
                }
            }

            return out.toArray(new Method[0]);
        }
    };

    private static final ClassValue<Method> AXIS = new ClassValue<>() {
        @Override
        protected Method computeValue(final Class<?> type) {
            try {
                Method method = type.getDeclaredMethod("axis");
                method.setAccessible(true);
                return method;
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    };

    private YSlab() {
    }

    /** Analysis result of one sampler subtree. */
    public static final class Info {
        /** Sub-volume evaluation gives identical values; caches are allowed (handled by mapping). */
        final boolean rowExact;
        /** Row-exact and reaches no cache. */
        final boolean pure;
        /** Pure and its value depends on Y only. */
        final boolean yOnly;
        /** Caches reached (not looking inside caches), in vanilla evaluation order. */
        final CachingDensitySampler[] caches;

        /** Sub-volume evaluation gives identical values (see {@link #rowExact}). */
        public boolean rowExact() {
            return this.rowExact;
        }

        /** Row-exact and reaches no cache: element-wise, no state. */
        public boolean pure() {
            return this.pure;
        }

        Info(final boolean rowExact, final boolean pure, final boolean yOnly, final CachingDensitySampler[] caches) {
            this.rowExact = rowExact;
            this.pure = pure;
            this.yOnly = yOnly;
            this.caches = caches;
        }
    }

    private static final Info UNKNOWN = new Info(false, false, false, new CachingDensitySampler[0]);

    /** Per range-choice sampler plan; computed once per sampler instance. */
    public static final class Plan {
        public final boolean enabled;
        final Info in;
        final Info out;
        final boolean inConst;
        final float inValue;
        final boolean outConst;
        final float outValue;

        Plan(final boolean enabled, final Info in, final Info out, final DensitySampler whenIn, final DensitySampler whenOut) {
            this.enabled = enabled;
            this.in = in;
            this.out = out;
            this.inConst = whenIn instanceof ConstantFunction.Sampler;
            this.inValue = this.inConst ? ((ConstantFunction.Sampler)whenIn).value() : 0.0F;
            this.outConst = whenOut instanceof ConstantFunction.Sampler;
            this.outValue = this.outConst ? ((ConstantFunction.Sampler)whenOut).value() : 0.0F;
        }
    }

    public static Plan plan(final DensitySampler input, final DensitySampler whenIn, final DensitySampler whenOut) {
        IdentityHashMap<DensitySampler, Info> memo = new IdentityHashMap<>();
        Info inputInfo;
        Info in;
        Info out;
        try {
            inputInfo = analyze(input, memo);
            in = analyze(whenIn, memo);
            out = analyze(whenOut, memo);
        } catch (Throwable t) {
            return new Plan(false, UNKNOWN, UNKNOWN, whenIn, whenOut);
        }

        boolean enabled = inputInfo.yOnly && (in.rowExact || out.rowExact);
        return new Plan(enabled, in, out, whenIn, whenOut);
    }

    private static final String INTERPOLATED = P + "op.InterpolatedFunction$Sampler";

    /**
     * The Y block alignment at which evaluating {@code sampler} on a row sub-range of a
     * block-step volume (same X/Z extent, rows starting at a multiple of the alignment in
     * absolute block Y, or at the volume's own bottom) gives the same element values as the
     * whole volume, for a tree that reaches no cache and has no other state; -1 if there is
     * none. Element-wise nodes, range choices, noise, gradients, constants and pure slices need
     * no alignment (1); an {@code interpolated} node over a pure input needs its Y cell size
     * (its {@code value += valueStep} chains start at cell bottoms, or at the volume bottom);
     * anything else (caches, splines, blending, beardifier, context-bound or modded samplers)
     * gives -1.
     */
    public static int cachelessAlignment(final DensitySampler sampler) {
        try {
            return cachelessAlignment(sampler, new IdentityHashMap<>(), 0, false);
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * {@link #cachelessAlignment} where caches are allowed: a cache counts with its input's
     * alignment. Meant for a tree evaluated on a row range with that range on the slab stack,
     * so that each cache it reaches is served on the same rows ({@link #cachedRows}).
     */
    static int cachedAlignment(final DensitySampler sampler) {
        try {
            return cachelessAlignment(sampler, new IdentityHashMap<>(), 0, true);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int cachelessAlignment(final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo, final int depth, final boolean caches) throws ReflectiveOperationException {
        if (depth > 64 || sampler == null) {
            return -1;
        }

        if (sampler instanceof FusedTail fused) {
            return cachelessAlignment(fused.original(), memo, depth + 1, caches);
        }

        if (sampler instanceof CachingDensitySampler caching) {
            return caches ? cachelessAlignment(caching.input(), memo, depth + 1, true) : -1;
        }

        if (sampler instanceof ConstantFunction.Sampler) {
            return 1;
        }

        Class<?> type = sampler.getClass();
        String name = type.getName();
        if (INTERPOLATED.equals(name)) {
            RecordComponent[] components = type.getRecordComponents();
            // (input, cellSizeXz, cellSizeY, cellSizeXzInv, cellSizeYInv)
            if (components == null || components.length != 5 || !"input".equals(components[0].getName()) || !"cellSizeY".equals(components[2].getName())) {
                return -1;
            }

            Method inputAccessor = components[0].getAccessor();
            inputAccessor.setAccessible(true);
            Method cellYAccessor = components[2].getAccessor();
            cellYAccessor.setAccessible(true);
            Info input = analyze((DensitySampler)inputAccessor.invoke(sampler), memo);
            int cellSizeY = (Integer)cellYAccessor.invoke(sampler);
            return input.pure && cellSizeY >= 1 && cellSizeY <= 64 ? cellSizeY : -1;
        }

        if (GRADIENTS.contains(name) || NOISE.equals(name) || SLICES.contains(name)) {
            return analyze(sampler, memo).pure ? 1 : -1;
        }

        if (!RANGE_CHOICE.equals(name) && !ELEMENTWISE.contains(name) && !SHIFTED_NOISE.contains(name)) {
            return -1;
        }

        Method[] components = SAMPLER_COMPONENTS.get(type);
        if (components == null) {
            return -1;
        }

        int align = 1;
        for (Method component : components) {
            int child = cachelessAlignment((DensitySampler)component.invoke(sampler), memo, depth + 1, caches);
            if (child < 1) {
                return -1;
            }

            align = lcm(align, child);
            if (align > 64) {
                return -1;
            }
        }

        return align;
    }

    private static int lcm(final int a, final int b) {
        int x = a;
        int y = b;
        while (y != 0) {
            int t = x % y;
            x = y;
            y = t;
        }

        return a / x * b;
    }

    /** {@link #analyzeRoot} with a caller's memo (plan time only). */
    static Info analyzeWith(final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo) {
        try {
            return analyze(sampler, memo);
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    /**
     * The caches a volume evaluation of a cache input or root reaches with the volume it was
     * given, as a tree: each {@link Deferral} is one cache, its {@code inner} the caches its own
     * input reaches (with the same volume), {@code nested} the ids of all caches below it.
     */
    public static final class Deferral {
        final CachingDensitySampler cache;
        final Deferral[] inner;
        final int[] nested;

        Deferral(final CachingDensitySampler cache, final Deferral[] inner, final int[] nested) {
            this.cache = cache;
            this.inner = inner;
            this.nested = nested;
        }
    }

    /**
     * The deferral plan of {@code sampler}: the caches it reaches directly (not through another
     * cache) with the volume it was given, in vanilla's evaluation order, each with its own
     * plan; null if some cache may be reached with another volume or the tree has nodes of
     * unknown behaviour. Element-wise nodes, range choices, noise, gradients and constants pass
     * the volume through; an {@code interpolated} node or a slice changes it and is accepted
     * only over a pure input (no cache below).
     */
    public static Deferral[] deferralPlan(final DensitySampler sampler) {
        try {
            return deferralPlan(sampler, new IdentityHashMap<>(), 0);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Deferral[] deferralPlan(final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo, final int depth) throws ReflectiveOperationException {
        List<CachingDensitySampler> top = new ArrayList<>();
        if (!collectCaches(sampler, memo, top, 0)) {
            return null;
        }

        Deferral[] out = new Deferral[top.size()];
        for (int i = 0; i < out.length; i++) {
            CachingDensitySampler cache = top.get(i);
            if (depth > 16) {
                return null;
            }

            Deferral[] inner = deferralPlan(cache.input(), memo, depth + 1);
            if (inner == null) {
                return null;
            }

            List<Integer> ids = new ArrayList<>();
            addIds(inner, ids);
            int[] nested = new int[ids.size()];
            for (int j = 0; j < nested.length; j++) {
                nested[j] = ids.get(j);
            }

            out[i] = new Deferral(cache, inner, nested);
        }

        return out;
    }

    private static void addIds(final Deferral[] plan, final List<Integer> ids) {
        for (Deferral d : plan) {
            ids.add(d.cache.id());
            addIds(d.inner, ids);
        }
    }

    /** The caches reached directly (not inside another cache's input), in evaluation order; false if unsure. */
    private static boolean collectCaches(
        final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo, final List<CachingDensitySampler> out, final int depth
    ) throws ReflectiveOperationException {
        if (depth > 64 || sampler == null) {
            return false;
        }

        if (sampler instanceof FusedTail fused) {
            return collectCaches(fused.original(), memo, out, depth + 1);
        }

        if (sampler instanceof CachingDensitySampler caching) {
            if (!out.contains(caching)) {
                out.add(caching);
            }

            return true;
        }

        if (sampler instanceof ConstantFunction.Sampler) {
            return true;
        }

        Class<?> type = sampler.getClass();
        String name = type.getName();
        if (INTERPOLATED.equals(name)) {
            RecordComponent[] components = type.getRecordComponents();
            if (components == null || components.length != 5 || !"input".equals(components[0].getName())) {
                return false;
            }

            Method inputAccessor = components[0].getAccessor();
            inputAccessor.setAccessible(true);
            return analyze((DensitySampler)inputAccessor.invoke(sampler), memo).pure;
        }

        if (GRADIENTS.contains(name) || NOISE.equals(name) || SLICES.contains(name)) {
            return analyze(sampler, memo).pure;
        }

        if (!RANGE_CHOICE.equals(name) && !ELEMENTWISE.contains(name) && !SHIFTED_NOISE.contains(name)) {
            return false;
        }

        Method[] components = SAMPLER_COMPONENTS.get(type);
        if (components == null) {
            return false;
        }

        if (RANGE_CHOICE.equals(name)) {
            // vanilla's volume path: whenInRange, input, whenOutOfRange
            return collectCaches((DensitySampler)components[1].invoke(sampler), memo, out, depth + 1)
                && collectCaches((DensitySampler)components[0].invoke(sampler), memo, out, depth + 1)
                && collectCaches((DensitySampler)components[2].invoke(sampler), memo, out, depth + 1);
        }

        for (Method component : components) {
            if (!collectCaches((DensitySampler)component.invoke(sampler), memo, out, depth + 1)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Leaves the cells of {@code plan} in the state a volume evaluation over {@code root} would
     * leave them, without evaluating anything. A cell that already holds {@code root} or is
     * marked for it is left alone with everything below it (vanilla would only copy it, and
     * not evaluate its input); every other cell is deferred (no buffer, marked for
     * {@code root}; see {@link BandState#defer}), then the caches its input reaches are
     * treated the same way (vanilla's fill evaluates the input over {@code root}). A deferred
     * cell is completed, filled or discarded by its next reader exactly where vanilla would
     * read or replace it. Nothing happens when caches are disabled.
     */
    public static void deferCaches(final SamplerContext context, final Deferral[] plan, final DensityVolume root) {
        for (Deferral d : plan) {
            int id = d.cache.id();
            SamplerContext.CacheCell cell = context.getCacheCell(id);
            if (cell == null) {
                return;
            }

            BandState bands = BandState.of(context);
            boolean marked = id < bands.full.length && bands.full[id] != null;
            if (marked ? bands.full[id].equals(root) : cell.buffer != null && root.equals(cell.volume)) {
                continue;
            }

            if (marked) {
                // marked for another volume: vanilla's cell holds that one and is replaced now
                bands.clear(id);
            }

            bands.defer(cell, id, root, d.nested);
            deferCaches(context, d.inner, root);
        }
    }

    /** Analysis of a whole sampler tree; {@link #UNKNOWN}-like (not row-exact) on any failure. */
    public static Info analyzeRoot(final DensitySampler sampler) {
        try {
            return analyze(sampler, new IdentityHashMap<>());
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    /**
     * Fills {@code output} with {@code sampler}'s volume values on the rows where
     * {@code rows[y]} is set; other rows are left untouched and must never be read. Side
     * effects (cache fills) are those of a full-volume evaluation. Returns false, doing
     * nothing, when the tree is not row-exact.
     */
    public static boolean sampleRows(
        final Info info, final DensitySampler sampler, final SamplerContext context, final DensityBuffer output, final DensityVolume volume, final boolean[] rows
    ) {
        if (!info.rowExact) {
            return false;
        }

        int count = 0;
        for (boolean row : rows) {
            if (row) {
                count++;
            }
        }

        if (count == volume.sizeY()) {
            sampler.sampleVolume(context, output, volume);
            return true;
        }

        SlabContext slabs = (SlabContext)context;
        int found = slabs.terrium$findSlab(volume);
        DensityVolume root = found < 0 ? volume : slabs.terrium$slabRoot(found);
        int rootOffset = found < 0 ? 0 : slabs.terrium$slabOffset(found);
        if (count == 0) {
            skipBranch(info, sampler, context, volume, root);
        } else {
            evalRows(sampler, sampler instanceof ConstantFunction.Sampler, sampler instanceof ConstantFunction.Sampler c ? c.value() : 0.0F, rows, true, context, output, volume, slabs, root, rootOffset);
        }

        return true;
    }

    private static Info analyze(final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo) throws ReflectiveOperationException {
        Info cached = memo.get(sampler);
        if (cached != null) {
            return cached;
        }

        Info info = analyzeUncached(sampler, memo);
        memo.put(sampler, info);
        return info;
    }

    private static Info analyzeUncached(final DensitySampler sampler, final IdentityHashMap<DensitySampler, Info> memo) throws ReflectiveOperationException {
        if (sampler instanceof FusedTail fused) {
            // Same volume semantics as the vanilla tree it wraps (at every volume).
            return analyze(fused.original(), memo);
        }

        if (sampler instanceof CachingDensitySampler caching) {
            return new Info(true, false, false, new CachingDensitySampler[]{caching});
        }

        Class<?> type = sampler.getClass();
        String name = type.getName();
        if (sampler instanceof ConstantFunction.Sampler) {
            return new Info(true, true, true, new CachingDensitySampler[0]);
        }

        if (GRADIENTS.contains(name)) {
            Method axis = AXIS.get(type);
            boolean yOnly = axis != null && axis.invoke(sampler) == Direction.Axis.Y;
            return new Info(true, true, yOnly, new CachingDensitySampler[0]);
        }

        if (NOISE.equals(name)) {
            return new Info(true, true, false, new CachingDensitySampler[0]);
        }

        Method[] components = SAMPLER_COMPONENTS.get(type);
        if (components == null) {
            return UNKNOWN;
        }

        if (SLICES.contains(name)) {
            // The input sees a volume built from the outer one; fine when it is pure.
            Info input = analyze((DensitySampler)components[0].invoke(sampler), memo);
            boolean ok = input.pure;
            return new Info(ok, ok, ok && SLICE_XZ.equals(name), new CachingDensitySampler[0]);
        }

        List<Info> children = new ArrayList<>(components.length);
        if (RANGE_CHOICE.equals(name)) {
            // Component order is (input, whenInRange, whenOutOfRange); vanilla's volume path
            // evaluates whenInRange, then input, then whenOutOfRange.
            DensitySampler input = (DensitySampler)components[0].invoke(sampler);
            DensitySampler whenIn = (DensitySampler)components[1].invoke(sampler);
            DensitySampler whenOut = (DensitySampler)components[2].invoke(sampler);
            children.add(analyze(whenIn, memo));
            children.add(analyze(input, memo));
            children.add(analyze(whenOut, memo));
        } else if (ELEMENTWISE.contains(name) || SHIFTED_NOISE.contains(name)) {
            for (Method component : components) {
                children.add(analyze((DensitySampler)component.invoke(sampler), memo));
            }
        } else {
            return UNKNOWN;
        }

        boolean rowExact = true;
        boolean pure = true;
        boolean yOnly = !SHIFTED_NOISE.contains(name);
        List<CachingDensitySampler> caches = new ArrayList<>();
        for (Info child : children) {
            rowExact &= child.rowExact;
            pure &= child.pure;
            yOnly &= child.yOnly;
            caches.addAll(Arrays.asList(child.caches));
        }

        return new Info(rowExact, pure && rowExact, yOnly && pure && rowExact, caches.toArray(new CachingDensitySampler[0]));
    }

    // ---------------------------------------------------------------------------------------
    // Evaluation

    /**
     * Slab path of {@code RangeChoiceFunction$Sampler.sampleVolume}. Returns false (nothing
     * done) when vanilla should run instead.
     */
    public static boolean sample(
        final Plan plan,
        final DensitySampler input,
        final float minInclusive,
        final float maxExclusive,
        final DensitySampler whenIn,
        final DensitySampler whenOut,
        final SamplerContext context,
        final DensityBuffer output,
        final DensityVolume volume
    ) {
        final int sizeY = volume.sizeY();
        if (sizeY < 2) {
            return false;
        }

        // Selector per row. It is pure and Y-only, so one column gives every row's value.
        boolean[] inRow = new boolean[sizeY];
        int inCount = 0;
        DensityVolume column = new DensityVolume(
            1, sizeY, 1, volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(), volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ()
        );
        try (ScopedDensityBuffer selector = context.acquireBuffer(column)) {
            input.sampleVolume(context, selector, column);
            for (int y = 0; y < sizeY; y++) {
                float value = selector.get(y);
                if (value >= minInclusive && value < maxExclusive) {
                    inRow[y] = true;
                    inCount++;
                }
            }
        }

        if (inCount > 0 && inCount < sizeY && !plan.in.rowExact && !plan.out.rowExact) {
            return false;
        }

        SlabContext slabs = (SlabContext)context;
        int found = slabs.terrium$findSlab(volume);
        DensityVolume root = found < 0 ? volume : slabs.terrium$slabRoot(found);
        int rootOffset = found < 0 ? 0 : slabs.terrium$slabOffset(found);

        // whenInRange first, as in vanilla.
        if (inCount == sizeY) {
            whenIn.sampleVolume(context, output, volume);
            skipBranch(plan.out, whenOut, context, volume, root);
            return true;
        }

        if (inCount == 0) {
            skipBranch(plan.in, whenIn, context, volume, root);
            whenOut.sampleVolume(context, output, volume);
            return true;
        }

        if (plan.in.rowExact) {
            evalRows(whenIn, plan.inConst, plan.inValue, inRow, true, context, output, volume, slabs, root, rootOffset);
        } else {
            whenIn.sampleVolume(context, output, volume);
        }

        if (plan.out.rowExact) {
            evalRows(whenOut, plan.outConst, plan.outValue, inRow, false, context, output, volume, slabs, root, rootOffset);
        } else {
            try (ScopedDensityBuffer full = context.acquireBuffer(volume)) {
                whenOut.sampleVolume(context, full, volume);
                copySelectedRows(full, output, volume, inRow, false);
            }
        }

        return true;
    }

    /** A branch that selects no row: vanilla still evaluates it, so reproduce its side effects. */
    private static void skipBranch(final Info info, final DensitySampler branch, final SamplerContext context, final DensityVolume volume, final DensityVolume root) {
        if (info.rowExact) {
            // Row-exact nodes have no state except caches; fill those as vanilla would.
            BandState bands = ((BandContext)context).terrium$bands(false);
            for (CachingDensitySampler cache : info.caches) {
                if (bands != null && bands.through == 0 && bands.isDeferred(cache.id()) && bands.markedFor(cache.id(), root)) {
                    // vanilla's cell holds root already: its read would only copy
                    continue;
                }

                ScopedDensityBuffer temp = fillCache(context, cache, root);
                if (temp != null) {
                    temp.close();
                }
            }
        } else {
            try (ScopedDensityBuffer discard = context.acquireBuffer(volume)) {
                branch.sampleVolume(context, discard, volume);
            }
        }
    }

    private static void evalRows(
        final DensitySampler branch,
        final boolean isConst,
        final float constValue,
        final boolean[] inRow,
        final boolean selectIn,
        final SamplerContext context,
        final DensityBuffer output,
        final DensityVolume volume,
        final SlabContext slabs,
        final DensityVolume root,
        final int rootOffset
    ) {
        final int sizeY = volume.sizeY();
        final int columns = volume.sizeX() * volume.sizeZ();
        final float[] out = output.values;
        int y = 0;
        while (y < sizeY) {
            if (inRow[y] != selectIn) {
                y++;
                continue;
            }

            int y0 = y;
            while (y < sizeY && inRow[y] == selectIn) {
                y++;
            }

            int rows = y - y0;
            if (isConst) {
                for (int c = 0, base = y0; c < columns; c++, base += sizeY) {
                    Arrays.fill(out, base, base + rows, constValue);
                }
                continue;
            }

            DensityVolume sub = new DensityVolume(
                volume.sizeX(),
                rows,
                volume.sizeZ(),
                volume.minBlockX(),
                volume.blockY(y0),
                volume.minBlockZ(),
                volume.stepBlockX(),
                volume.stepBlockY(),
                volume.stepBlockZ()
            );
            try (ScopedDensityBuffer temp = context.acquireBuffer(sub)) {
                slabs.terrium$pushSlab(sub, root, rootOffset + y0);
                try {
                    branch.sampleVolume(context, temp, sub);
                } finally {
                    slabs.terrium$popSlab();
                }

                final float[] src = temp.values;
                for (int c = 0, srcBase = 0, dstBase = y0; c < columns; c++, srcBase += rows, dstBase += sizeY) {
                    System.arraycopy(src, srcBase, out, dstBase, rows);
                }
            }
        }
    }

    private static void copySelectedRows(final DensityBuffer from, final DensityBuffer to, final DensityVolume volume, final boolean[] inRow, final boolean selectIn) {
        final int sizeY = volume.sizeY();
        final int columns = volume.sizeX() * volume.sizeZ();
        final float[] src = from.values;
        final float[] dst = to.values;
        int y = 0;
        while (y < sizeY) {
            if (inRow[y] != selectIn) {
                y++;
                continue;
            }

            int y0 = y;
            while (y < sizeY && inRow[y] == selectIn) {
                y++;
            }

            int rows = y - y0;
            for (int c = 0, base = y0; c < columns; c++, base += sizeY) {
                System.arraycopy(src, base, dst, base, rows);
            }
        }
    }

    /**
     * Vanilla's {@code SamplerContext.sampleVolumeCached} for {@code root}, minus the final copy.
     * Returns a temporary buffer holding the values when caches are disabled (the caller closes
     * it), otherwise null; the values are then in the cache cell.
     */
    private static ScopedDensityBuffer fillCache(final SamplerContext context, final CachingDensitySampler cache, final DensityVolume root) {
        SamplerContext.CacheCell cell = context.getCacheCell(cache.id());
        BandState bands = ((BandContext)context).terrium$bands(false);
        if (cell != null && bands != null) {
            if (bands.through == 0 && bands.isDeferred(cache.id())) {
                // a deferred cell (see deferCaches) is filled as vanilla's read would
                bands.resolveDeferred(context, cache.id(), cache.input(), root);
            } else {
                // a partial cell (see Bands) is completed before any read
                bands.touch(context, cache.id(), cache.input());
            }
        }

        if (cell == null) {
            ScopedDensityBuffer temp = context.acquireBuffer(root);
            cache.input().sampleVolume(context, temp, root);
            return temp;
        }

        if (cell.buffer == null || !root.equals(cell.volume)) {
            if (cell.buffer != null) {
                cell.buffer.close();
            }

            cell.volume = root;
            cell.buffer = context.acquireBuffer(root);
            cache.input().sampleVolume(context, cell.buffer, root);
        }

        return null;
    }

    /**
     * Per cache: {alignment, nested ids} of its input for band-row cells, or {-1, null}. Held on
     * the sampler ({@link RowPlanHolder}): racing first calls compute the same plan, and the
     * volatile field publishes the filled array.
     */
    private static Object[] rowPlan(final CachingDensitySampler cache) {
        RowPlanHolder holder = (RowPlanHolder)(Object)cache;
        Object[] plan = holder.terrium$rowPlan();
        if (plan == null) {
            plan = computeRowPlan(cache);
            holder.terrium$setRowPlan(plan);
        }

        return plan;
    }

    private static Object[] computeRowPlan(final CachingDensitySampler cache) {
        int align = cachedAlignment(cache.input());
        Deferral[] inner = deferralPlan(cache.input());
        int[] nested = null;
        if (align >= 1 && align <= 64 && inner != null) {
            List<Integer> ids = new ArrayList<>();
            addIds(inner, ids);
            nested = new int[ids.size()];
            for (int i = 0; i < nested.length; i++) {
                nested[i] = ids.get(i);
            }
        }

        return nested == null ? new Object[]{-1, null} : new Object[]{align, nested};
    }

    /**
     * Band-row cells (only while an ore-vein compile prefills, {@link BandState#rowCells}): a
     * cache reached with slab sub-volume {@code sub} of {@code root}, whose cell is not
     * vanilla's {@code root} cell, is evaluated on the slab's rows only and left as a partial
     * deferred cell: values over rows {@code lo..hi}, marked for {@code root}. {@code lo} is
     * the slab's bottom widened down to a multiple of the input's Y alignment
     * ({@link #cachedAlignment}) in absolute block Y, or to the root's bottom; {@code hi} is the
     * slab's top widened up to one below such a multiple, or to the root's top. On such a range
     * every element equals the root evaluation's (extent independence: interpolation chains
     * start at cell bottoms, or the root's bottom, in both, and the top cell has its upper
     * corner level in both). The input is evaluated with the range on the slab stack, so the
     * caches it reaches are served the same way. A later slab read inside the range copies from
     * it; any other read resolves the deferred cell ({@link BandState#resolveDeferred},
     * {@link BandState#touch}). Returns false (nothing done) when this does not apply.
     */
    private static boolean partialRows(
        final SamplerContext context, final BandState bands, final CachingDensitySampler cache, final DensityBuffer output, final DensityVolume sub, final DensityVolume root
    ) {
        SamplerContext.CacheCell cell = context.getCacheCell(cache.id());
        if (cell == null || sub.stepBlockX() != 1 || sub.stepBlockY() != 1 || sub.stepBlockZ() != 1 || root.stepBlockY() != 1
            || sub.sizeX() != root.sizeX() || sub.sizeZ() != root.sizeZ() || sub.minBlockX() != root.minBlockX() || sub.minBlockZ() != root.minBlockZ()
            || root.stepBlockX() != 1 || root.stepBlockZ() != 1) {
            return false;
        }

        final int id = cache.id();
        final boolean marked = id < bands.full.length && bands.full[id] != null;
        if (marked) {
            if (!bands.isDeferred(id) || !bands.full[id].equals(root)) {
                return false;
            }

            DensityVolume have = cell.volume;
            if (cell.buffer != null && have != null) {
                if (have.minBlockY() <= sub.minBlockY() && have.maxBlockY() >= sub.maxBlockY() && have.sizeX() == sub.sizeX() && have.sizeZ() == sub.sizeZ()
                    && have.minBlockX() == sub.minBlockX() && have.minBlockZ() == sub.minBlockZ() && have.stepBlockY() == 1) {
                    copyRows(cell.buffer.values, have, output.values, sub);
                    return true;
                }

                return false;
            }

            // deferred without values: vanilla holds root; evaluating now must leave nested cells alone
            if (!bands.nestedSafe(context, id)) {
                return false;
            }
        } else if (cell.buffer != null && root.equals(cell.volume)) {
            return false;
        }

        Object[] plan = rowPlan(cache);
        int align = (Integer)plan[0];
        if (align < 1) {
            return false;
        }

        int lo = Math.max(root.minBlockY(), Math.floorDiv(sub.minBlockY(), align) * align);
        int hi = Math.min(root.maxBlockY(), Math.floorDiv(sub.maxBlockY(), align) * align + align - 1);
        int rows = hi - lo + 1;
        if (rows >= root.sizeY()) {
            return false;
        }

        if (marked) {
            bands.clear(id);
        }

        if (cell.buffer != null) {
            cell.buffer.close();
            cell.buffer = null;
        }

        cell.volume = null;
        DensityVolume range = new DensityVolume(root.sizeX(), rows, root.sizeZ(), root.minBlockX(), lo, root.minBlockZ(), 1, 1, 1);
        ScopedDensityBuffer buffer = context.acquireBuffer(range);
        SlabContext slabs = (SlabContext)context;
        slabs.terrium$pushSlab(range, root, lo - root.minBlockY());
        try {
            cache.input().sampleVolume(context, buffer, range);
        } finally {
            slabs.terrium$popSlab();
        }

        bands.deferPartial(cell, id, root, (int[])plan[1], range, buffer);
        copyRows(buffer.values, range, output.values, sub);
        return true;
    }

    /** Copies the rows of {@code to} (same X/Z extent) out of {@code from}, which contains them. */
    private static void copyRows(final float[] src, final DensityVolume from, final float[] dst, final DensityVolume to) {
        final int rows = to.sizeY();
        final int fromRows = from.sizeY();
        final int columns = to.sizeX() * to.sizeZ();
        final int offset = to.minBlockY() - from.minBlockY();
        for (int c = 0, srcBase = offset, dstBase = 0; c < columns; c++, srcBase += fromRows, dstBase += rows) {
            System.arraycopy(src, srcBase, dst, dstBase, rows);
        }
    }

    /**
     * A cache reached with a slab sub-volume: fill it with the volume vanilla would have used
     * ({@code root}) and copy the slab's rows out of it.
     */
    public static void cachedRows(
        final SamplerContext context,
        final CachingDensitySampler cache,
        final DensityBuffer output,
        final DensityVolume sub,
        final DensityVolume root,
        final int rootOffset
    ) {
        BandState bands = ((BandContext)context).terrium$bands(false);
        if (bands != null && bands.rowCells > 0 && bands.through == 0 && partialRows(context, bands, cache, output, sub, root)) {
            return;
        }

        ScopedDensityBuffer temp = fillCache(context, cache, root);
        try {
            DensityBuffer source = temp != null ? temp : context.getCacheCell(cache.id()).buffer;
            final float[] src = source.values;
            final float[] dst = output.values;
            final int rows = sub.sizeY();
            final int rootRows = root.sizeY();
            final int columns = sub.sizeX() * sub.sizeZ();
            for (int c = 0, srcBase = rootOffset, dstBase = 0; c < columns; c++, srcBase += rootRows, dstBase += rows) {
                System.arraycopy(src, srcBase, dst, dstBase, rows);
            }
        } finally {
            if (temp != null) {
                temp.close();
            }
        }
    }
}
