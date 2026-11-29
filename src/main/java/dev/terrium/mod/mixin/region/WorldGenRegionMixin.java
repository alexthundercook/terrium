package dev.terrium.mod.mixin.region;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.terrium.mod.compat.LoadConflicts;
import dev.terrium.mod.region.BiomeVerdicts;
import dev.terrium.mod.region.RegionChunks;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * WorldGenRegion chunk lookups through a flat table built once in the constructor.
 *
 * <p>The region's {@code cache} is filled eagerly in the constructor and never changes, and
 * {@code generatingStep}'s dependencies are fixed, so for every chunk within the dependency radius
 * the table holds exactly what vanilla's {@code getChunk} computes per call: the cached chunk and
 * the index of the maximum status its distance allows. A lookup that the table cannot answer
 * with a chunk (outside the radius, null chunk, status too high) falls through to vanilla's own
 * body, which throws the same report. The table is written once before the region is used and only read
 * after, so it is safe for any thread that may see the region.
 */
@Mixin(WorldGenRegion.class)
abstract class WorldGenRegionMixin implements RegionChunks {
    @Shadow @Final private StaticCache2D<@Nullable ChunkAccess> cache;
    @Shadow @Final private ChunkAccess center;
    @Shadow @Final private ChunkStep generatingStep;
    @Shadow @Final private int centerChunkX;
    @Shadow @Final private int centerChunkZ;
    @Shadow @Final @Mutable private EnvironmentAttributeSystem environmentAttributes;

    @Unique private int terrium$radius = -1;
    @Unique private int terrium$width;
    @Unique private @Nullable ChunkAccess[] terrium$chunks = new ChunkAccess[0];
    @Unique private int[] terrium$maxStatus = new int[0];

    @Inject(method = "<init>", at = @At("TAIL"))
    private void terrium$buildTable(final CallbackInfo ci) {
        ChunkDependencies deps = this.generatingStep.directDependencies();
        int radius = deps.size() - 1;
        int width = 2 * radius + 1;
        int n = radius < 0 ? 0 : width * width;
        ChunkAccess[] chunks = new ChunkAccess[n];
        int[] maxStatus = new int[n];
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int x = this.centerChunkX + dx;
                int z = this.centerChunkZ + dz;
                int i = (dx + radius) * width + (dz + radius);
                if (this.cache.contains(x, z)) {
                    chunks[i] = this.cache.get(x, z);
                    maxStatus[i] = deps.get(Math.max(Math.abs(dx), Math.abs(dz))).getIndex();
                }
            }
        }
        this.terrium$radius = radius;
        this.terrium$width = width;
        this.terrium$maxStatus = maxStatus;
        this.terrium$chunks = chunks;
    }

    /** No other mod's mixin handler on this class: the cache mapping below may replace vanilla's. */
    @Unique private static final boolean terrium$alone = LoadConflicts.alone(WorldGenRegion.class);

    /**
     * The region's chunk cache, built over the dependency radius only. Vanilla maps the whole
     * worst-case task cache, but every cell outside the dependency radius maps to null and is never
     * read ({@code getChunk} reads {@code cache} only when the distance is below the dependency
     * count). The cells inside get the same {@code getChunkIfPresentUnchecked(maxAllowedStatus)}
     * read, at the same time (here, in the constructor). When the task cache does not cover the
     * radius (never for vanilla's pyramid), vanilla's mapping runs. A wrap rather than a redirect,
     * so another mod's redirect or wrap of this call still applies; when another mod has handlers on
     * this class, the original call (theirs, or vanilla's mapping) runs unchanged.
     */
    @WrapOperation(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/StaticCache2D;map(Lnet/minecraft/util/StaticCache2D$MappingFunction;)Lnet/minecraft/util/StaticCache2D;")
    )
    @SuppressWarnings({"rawtypes", "unchecked"}) // reason: raw StaticCache2D to match the wrapped map call's erased signature; every cell holds a GenerationChunkHolder and maps to its ChunkAccess as vanilla's function does
    private StaticCache2D terrium$mapCache(final StaticCache2D holders, final StaticCache2D.MappingFunction function,
            final Operation<StaticCache2D> original, @Local(argsOnly = true) final ChunkStep step,
            @Local(argsOnly = true) final ChunkAccess centerArg) {
        ChunkDependencies deps = step.directDependencies();
        int radius = deps.size() - 1;
        ChunkPos pos = centerArg.getPos();
        int cx = pos.x();
        int cz = pos.z();
        if (!terrium$alone || radius < 0 || !holders.contains(cx - radius, cz - radius) || !holders.contains(cx + radius, cz + radius)) {
            return original.call(holders, function);
        }
        return StaticCache2D.create(cx, cz, radius, (x, z) -> {
            ChunkStatus maxAllowedStatus = deps.get(Math.max(Math.abs(x - cx), Math.abs(z - cz)));
            return ((GenerationChunkHolder) holders.get(x, z)).getChunkIfPresentUnchecked(maxAllowedStatus);
        });
    }

    @Unique private @Nullable BiomeVerdicts terrium$verdicts;

    @Override
    public int terrium$centerChunkX() {
        return this.centerChunkX;
    }

    @Override
    public int terrium$centerChunkZ() {
        return this.centerChunkZ;
    }

    @Override
    public BiomeVerdicts terrium$biomeVerdicts() {
        BiomeVerdicts verdicts = this.terrium$verdicts;
        if (verdicts == null) {
            verdicts = new BiomeVerdicts();
            this.terrium$verdicts = verdicts;
        }

        return verdicts;
    }

    @Override
    public @Nullable ChunkAccess terrium$visibleChunk(final int chunkX, final int chunkZ, final ChunkStatus status) {
        int r = this.terrium$radius;
        int dx = chunkX - this.centerChunkX + r;
        int dz = chunkZ - this.centerChunkZ + r;
        int w = this.terrium$width;
        if (dx < 0 || dz < 0 || dx >= w || dz >= w) {
            return null;
        }
        int i = dx * w + dz;
        ChunkAccess chunk = this.terrium$chunks[i];
        return chunk != null && status.getIndex() <= this.terrium$maxStatus[i] ? chunk : null;
    }

    /** Table hit: the cached chunk (EMPTY passes every allowed status); a miss runs vanilla. */
    @Inject(method = "getChunk(II)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"), cancellable = true)
    private void terrium$getChunk2(final int chunkX, final int chunkZ, final CallbackInfoReturnable<ChunkAccess> cir) {
        int r = this.terrium$radius;
        int dx = chunkX - this.centerChunkX + r;
        int dz = chunkZ - this.centerChunkZ + r;
        int w = this.terrium$width;
        if (dx >= 0 && dz >= 0 && dx < w && dz < w) {
            ChunkAccess chunk = this.terrium$chunks[dx * w + dz];
            if (chunk != null) {
                cir.setReturnValue(chunk);
            }
        }
    }

    /** Table hit: the chunk vanilla returns; a miss runs vanilla's body (same exception). */
    @Inject(
        method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
        at = @At("HEAD"),
        cancellable = true
    )
    private void terrium$getChunk4(final int chunkX, final int chunkZ, final ChunkStatus targetStatus, final boolean loadOrGenerate,
            final CallbackInfoReturnable<ChunkAccess> cir) {
        ChunkAccess hit = this.terrium$visibleChunk(chunkX, chunkZ, targetStatus);
        if (hit != null) {
            cir.setReturnValue(hit);
        }
    }

    /**
     * Lazy {@code environmentAttributes}: the constructor skips the static-layer build (it only
     * reads the region's immutable dimension type, the frozen biome registry and the region's own
     * {@code BiomeManager}; it registers nothing and draws no randomness) and leaves the field null.
     * The first {@code environmentAttributes()} call builds it with vanilla's exact expression, so
     * the system captures the same {@code BiomeManager} and registries. Worldgen readers (spawning,
     * lava) run on the region's own task thread, as does the constructor.
     */
    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$Builder;addStaticLayers(Lnet/minecraft/world/level/LevelAccessor;)Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$Builder;")
    )
    private EnvironmentAttributeSystem.Builder terrium$skipStaticLayers(final EnvironmentAttributeSystem.Builder builder, final LevelAccessor level) {
        return builder;
    }

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem$Builder;build()Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;")
    )
    private @Nullable EnvironmentAttributeSystem terrium$skipBuild(final EnvironmentAttributeSystem.Builder builder) {
        return null;
    }

    @Inject(method = "environmentAttributes", at = @At("HEAD"))
    private void terrium$lazyEnvironmentAttributes(final CallbackInfoReturnable<?> cir) {
        if (this.environmentAttributes == null) {
            this.environmentAttributes = EnvironmentAttributeSystem.builder().addStaticLayers((LevelAccessor) (Object) this).build();
        }
    }
}
