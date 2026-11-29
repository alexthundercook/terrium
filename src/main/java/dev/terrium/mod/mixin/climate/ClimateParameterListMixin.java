package dev.terrium.mod.mixin.climate;

import dev.terrium.mod.climate.ClimateLookup;
import dev.terrium.mod.climate.ClimateLookupHolder;
import net.minecraft.world.level.biome.Climate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@code ParameterList.findValueIndex(TargetPoint)} through {@link ClimateLookup}: the same value
 * and the same {@code lastResult} update as vanilla's RTree search, computed by a depth-grouped
 * index with a per-thread column cache. The custom-metric overload stays vanilla.
 */
@Mixin(Climate.ParameterList.class)
abstract class ClimateParameterListMixin<T> implements ClimateLookupHolder {
    @Shadow @Final private Climate.RTree<T> index;

    @Unique
    private volatile ClimateLookup terrium$lookup;

    @Override
    public ClimateLookup terrium$climateLookup() {
        ClimateLookup l = terrium$lookup;
        if (l == null) {
            synchronized (this) {
                l = terrium$lookup;
                if (l == null) {
                    l = ClimateLookup.build(index);
                    terrium$lookup = l;
                }
            }
        }
        return l;
    }

    /**
     * @author terrium
     * @reason exact climate index with vanilla's warm-start tie rule
     */
    @Overwrite
    @SuppressWarnings("unchecked") // reason: the index stores the tree's leaves, whose values are this list's T
    public T findValueIndex(final Climate.TargetPoint target) {
        ClimateLookup l = terrium$climateLookup();
        if (l != ClimateLookup.DISABLED) {
            Object v = l.find(target);
            if (v != ClimateLookup.FALLBACK) {
                return (T) v;
            }
        }
        return index.search(target, Climate.RTree.Node::distance);
    }
}
