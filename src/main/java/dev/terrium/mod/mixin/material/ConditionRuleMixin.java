package dev.terrium.mod.mixin.material;

import dev.terrium.mod.material.Horizon;
import dev.terrium.mod.material.RuleMasks;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ConditionRule.class)
public abstract class ConditionRuleMixin {
    @Shadow
    @Final
    private MaterialCondition ifTrue;

    @Shadow
    @Final
    private MaterialRule thenRun;

    /**
     * @author terrium
     * @reason Same compile order and evaluation; also records the Y levels where the rule may return
     *     non-null, and the stability horizon of each evaluation.
     */
    @Overwrite
    public RuleEvaluator compile(final MaterialRuleContext context) {
        ConditionEvaluator ifTrue = this.ifTrue.compile(context);
        RuleEvaluator thenRun = this.thenRun.compile(context);
        return RuleMasks.conditionRule(this.ifTrue, ifTrue, thenRun, context, ((Horizon.Holder)(Object)context).terrium$horizon());
    }
}
