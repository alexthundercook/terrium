package dev.terrium.mod.mixin.density;

import dev.terrium.mod.density.YSlab;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * {@code interval_select} evaluates only the variants some element selects.
 *
 * <p>Vanilla samples the selector, then every variant over the whole volume, then picks per
 * element. Here the selector values are scanned first with the sampler's own
 * {@code selectSamplerIndex}, and only the selected variants are sampled, each over the whole
 * volume with the same call as vanilla's. A selected variant's buffer holds vanilla's values;
 * an unselected variant's buffer is never read by the pick loop. Skipping its call changes
 * nothing else only if the variant has no side effect, so this path is taken only when every
 * variant is pure ({@link YSlab#analyzeRoot}: element-wise, no cache, no context state);
 * otherwise vanilla's body runs. The selector itself is evaluated exactly as in vanilla.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.IntervalSelectFunction$Sampler")
public abstract class IntervalSelectSamplerMixin {
    @Shadow @Final private DensitySampler input;
    @Shadow @Final private DensitySampler[] samplers;

    /** 0 not analysed, 1 every variant pure (at most 32), 2 otherwise. */
    @Unique private volatile int terrium$pureVariants;

    @Shadow
    private int selectSamplerIndex(final float input) {
        throw new AssertionError();
    }

    @Unique
    private boolean terrium$skippable() {
        int state = this.terrium$pureVariants;
        if (state == 0) {
            boolean pure = this.samplers.length <= 32;
            for (int i = 0; pure && i < this.samplers.length; i++) {
                pure = YSlab.analyzeRoot(this.samplers[i]).pure();
            }

            state = pure ? 1 : 2;
            this.terrium$pureVariants = state;
        }

        return state == 1;
    }

    /**
     * @author terrium
     * @reason only the selected variants are sampled; identical output
     */
    @Overwrite
    public void sampleVolume(final SamplerContext context, final DensityBuffer outputBuffer, final DensityVolume volume) {
        this.input.sampleVolume(context, outputBuffer, volume);
        final DensitySampler[] samplers = this.samplers;
        final int size = outputBuffer.size();
        if (!this.terrium$skippable()) {
            ScopedDensityBuffer[] buffers = new ScopedDensityBuffer[samplers.length];
            try {
                for (int i = 0; i < samplers.length; i++) {
                    ScopedDensityBuffer buffer = context.acquireBuffer(volume);
                    buffers[i] = buffer;
                    samplers[i].sampleVolume(context, buffer, volume);
                }

                for (int i = 0; i < size; i++) {
                    int samplerIndex = this.selectSamplerIndex(outputBuffer.get(i));
                    outputBuffer.set(i, buffers[samplerIndex].get(i));
                }
            } finally {
                for (ScopedDensityBuffer buffer : buffers) {
                    if (buffer != null) {
                        buffer.close();
                    }
                }
            }

            return;
        }

        final int all = samplers.length == 32 ? -1 : (1 << samplers.length) - 1;
        int selected = 0;
        for (int i = 0; i < size && selected != all; i++) {
            selected |= 1 << this.selectSamplerIndex(outputBuffer.get(i));
        }

        if (Integer.bitCount(selected) == 1 && size == volume.size()) {
            // every element picks this variant: its values are the output
            samplers[Integer.numberOfTrailingZeros(selected)].sampleVolume(context, outputBuffer, volume);
            return;
        }

        ScopedDensityBuffer[] buffers = new ScopedDensityBuffer[samplers.length];
        try {
            for (int i = 0; i < samplers.length; i++) {
                if ((selected & 1 << i) != 0) {
                    ScopedDensityBuffer buffer = context.acquireBuffer(volume);
                    buffers[i] = buffer;
                    samplers[i].sampleVolume(context, buffer, volume);
                }
            }

            for (int i = 0; i < size; i++) {
                int samplerIndex = this.selectSamplerIndex(outputBuffer.get(i));
                outputBuffer.set(i, buffers[samplerIndex].get(i));
            }
        } finally {
            for (ScopedDensityBuffer buffer : buffers) {
                if (buffer != null) {
                    buffer.close();
                }
            }
        }
    }
}
