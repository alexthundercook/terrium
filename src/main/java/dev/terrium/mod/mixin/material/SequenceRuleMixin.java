package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.Horizon;
import dev.terrium.mod.material.RuleMasks;
import java.util.List;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(SequenceRule.class)
public abstract class SequenceRuleMixin {
    @Shadow
    @Final
    private List<MaterialRule> sequence;

    /**
     * @author terrium
     * @reason Same compile order; the evaluator skips children that provably return null at the block's Y.
     */
    @Overwrite
    public RuleEvaluator compile(final MaterialRuleContext context) {
        if (this.sequence.size() == 1) {
            return this.sequence.getFirst().compile(context);
        }

        RuleEvaluator[] sequence = new RuleEvaluator[this.sequence.size()];

        for (int i = 0; i < sequence.length; i++) {
            sequence[i] = this.sequence.get(i).compile(context);
        }

        return RuleMasks.sequenceRule(sequence, context, ((Horizon.Holder)(Object)context).terrium$horizon());
    }
}
