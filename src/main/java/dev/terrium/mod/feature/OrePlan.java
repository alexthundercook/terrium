package dev.terrium.mod.feature;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.AllOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.AlwaysTrueTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.AnyOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockStateMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.HeightMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.NotRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RandomBlockMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RandomBlockStateMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;

/**
 * Immutable per-OreFeature classification of its targets' rule tests.
 *
 * <ul>
 *   <li>{@link #PURE}: the verdict is a function of the BlockState only and the test never
 *       reads the position or draws from the random. Identified structurally by exact class
 *       (subclasses from mods are never assumed pure). Its verdict can be cached per state.</li>
 *   <li>{@link #GUARDED}: {@code RandomBlockMatchTest}/{@code RandomBlockStateMatchTest}.
 *       Vanilla evaluates {@code match && random.nextFloat() < p}: when the state-only match is
 *       false, the verdict is false and nothing is drawn. The match is cached per state; when
 *       it is true the real {@code test} runs (it re-checks the match, then draws).</li>
 *   <li>{@link #OPAQUE}: anything else; the real {@code test} runs for every block.</li>
 * </ul>
 */
public final class OrePlan {
    public static final byte PURE = 0;
    public static final byte GUARDED = 1;
    public static final byte OPAQUE = 2;
    /** RNG-free, verdict depends on the state and pos.getY() only (HeightMatchTest inside). */
    public static final byte YDEP = 3;

    public final int count;
    public final RuleTest[] tests;
    /** The state-only test whose verdict is cached (the test itself for PURE, its guard for GUARDED). */
    public final RuleTest[] cacheTests;
    public final byte[] kinds;
    public final BlockState[] states;
    public final boolean hasYdep;
    /** Per-thread verdict tables; each thread only ever touches its own table. */
    final ThreadLocal<VerdictTable> tables = ThreadLocal.withInitial(() -> new VerdictTable(this));

    private OrePlan(final List<BlockReplacement> targets) {
        this.count = targets.size();
        this.tests = new RuleTest[this.count];
        this.cacheTests = new RuleTest[this.count];
        this.kinds = new byte[this.count];
        this.states = new BlockState[this.count];
        for (int k = 0; k < this.count; k++) {
            BlockReplacement replacement = targets.get(k);
            RuleTest test = replacement.target();
            this.tests[k] = test;
            this.states[k] = replacement.state();
            if (k >= 63) {
                this.kinds[k] = OPAQUE;
                this.cacheTests[k] = null;
            } else if (classify(test, 0) == C_STATE) {
                this.kinds[k] = PURE;
                this.cacheTests[k] = test;
            } else if (classify(test, 0) == C_HEIGHT) {
                this.kinds[k] = YDEP;
                this.cacheTests[k] = test;
            } else if (test.getClass() == RandomBlockMatchTest.class) {
                this.kinds[k] = GUARDED;
                this.cacheTests[k] = new BlockMatchTest(((RandomBlockMatchTest) test).block);
            } else if (test.getClass() == RandomBlockStateMatchTest.class) {
                this.kinds[k] = GUARDED;
                this.cacheTests[k] = new BlockStateMatchTest(((RandomBlockStateMatchTest) test).blockState);
            } else {
                this.kinds[k] = OPAQUE;
                this.cacheTests[k] = null;
            }
        }
        this.hasYdep = anyYdep(this.kinds);
    }

    private static boolean anyYdep(final byte[] kinds) {
        for (byte b : kinds) {
            if (b == YDEP) {
                return true;
            }
        }
        return false;
    }

    public static OrePlan of(final List<BlockReplacement> targets) {
        return new OrePlan(targets);
    }

    /**
     * Whether some target can accept a state of {@code airLike} (the {@code isAir()} states) under
     * the tags bound now: PURE and GUARDED by their state-only test on each state, YDEP on each state
     * at every y a level can have, OPAQUE always. None of these tests reads the random (by their
     * classes), so a fixed one is passed.
     */
    public boolean acceptsAny(final List<BlockState> airLike) {
        RandomSource random = RandomSource.create(0L);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int k = 0; k < this.count; k++) {
            RuleTest test = this.cacheTests[k];
            switch (this.kinds[k]) {
                case PURE, GUARDED -> {
                    for (BlockState state : airLike) {
                        if (test.test(state, pos, random)) {
                            return true;
                        }
                    }
                }
                case YDEP -> {
                    for (BlockState state : airLike) {
                        for (int y = DimensionType.MIN_Y; y <= DimensionType.MAX_Y; y++) {
                            if (test.test(state, pos.setY(y), random)) {
                                return true;
                            }
                        }
                    }
                }
                default -> {
                    return true;
                }
            }
        }

        return false;
    }

    private static final int C_OTHER = -1;
    private static final int C_STATE = 0;
    private static final int C_HEIGHT = 1;

    /**
     * Structural classification by exact class: C_STATE when the verdict depends only on the
     * state, C_HEIGHT when it depends only on the state and pos.getY() (HeightMatchTest),
     * neither drawing from the random; C_OTHER otherwise (random, unknown or mod subclasses).
     */
    private static int classify(final RuleTest test, final int depth) {
        if (test == null || depth > 32) {
            return C_OTHER;
        }
        Class<?> c = test.getClass();
        if (c == AlwaysTrueTest.class || c == BlockMatchTest.class || c == BlockStateMatchTest.class || c == TagMatchTest.class) {
            return C_STATE;
        }
        if (c == HeightMatchTest.class) {
            return C_HEIGHT;
        }
        if (c == AnyOfRuleTest.class) {
            return classifyAll(((AnyOfRuleTest) test).rules, depth);
        }
        if (c == AllOfRuleTest.class) {
            return classifyAll(((AllOfRuleTest) test).rules, depth);
        }
        if (c == NotRuleTest.class) {
            return classify(((NotRuleTest) test).rule, depth + 1);
        }
        return C_OTHER;
    }

    private static int classifyAll(final List<RuleTest> rules, final int depth) {
        if (rules == null) {
            return C_OTHER;
        }
        int result = C_STATE;
        for (RuleTest rule : rules) {
            int c = classify(rule, depth + 1);
            if (c == C_OTHER) {
                return C_OTHER;
            }
            result = Math.max(result, c);
        }
        return result;
    }
}
