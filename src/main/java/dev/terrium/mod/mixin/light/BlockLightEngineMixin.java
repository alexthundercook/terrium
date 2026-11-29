package dev.terrium.mod.mixin.light;

import dev.terrium.mod.light.LightStateReader;
import dev.terrium.mod.light.LightStorageFast;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.BlockLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Block light propagation with the same section-local fast path as
 * {@link SkyLightEngineMixin} (see there for why the cached layer stays right). Block
 * light has no empty-section propagation, so the only difference from vanilla is how a
 * same-section neighbour's level and state are read and written.
 */
@Mixin(BlockLightEngine.class)
@SuppressWarnings({"rawtypes", "unchecked"}) // reason: raw LightEngine supertype, whose storage type arguments are not visible here; storage is only used through its LightStorageFast cast
abstract class BlockLightEngineMixin extends LightEngine {
    @Shadow @Final private BlockPos.MutableBlockPos mutablePos;

    protected BlockLightEngineMixin() {
        super(null, null);
    }

    @Shadow
    private int getEmission(final long blockNode, final BlockState state) {
        throw new AssertionError();
    }

    /**
     * Replaces the vanilla body (kept in place for other mods' injectors): section-local fast path; identical reads, writes and enqueues
     */
    @Inject(method = "propagateIncrease", at = @At("HEAD"), cancellable = true)
    private void terrium$propagateIncrease(final long fromNode, final long increaseData, final int fromLevel, final CallbackInfo ci) {
        // Kept tiny so C2 inlines it and the CallbackInfo is scalar-replaced.
        ci.cancel();
        this.terrium$propagateIncreaseFast(fromNode, increaseData, fromLevel);
    }

    @Unique
    private void terrium$propagateIncreaseFast(final long fromNode, final long increaseData, final int fromLevel) {
        BlockState fromState = null;
        LightStorageFast storage = (LightStorageFast)this.storage;
        LightStateReader reader = (LightStateReader)(Object)this;
        BlockPos.MutableBlockPos pos = this.mutablePos;
        int fromX = BlockPos.getX(fromNode);
        int fromY = BlockPos.getY(fromNode);
        int fromZ = BlockPos.getZ(fromNode);
        int localX = fromX & 15;
        int localY = fromY & 15;
        int localZ = fromZ & 15;
        long fromSection = SectionPos.blockToSection(fromNode);
        DataLayer layer = null;
        boolean resolved = false;
        boolean writable = false;

        for (Direction propagationDirection : PROPAGATION_DIRECTIONS) {
            if (LightEngine.QueueEntry.shouldPropagateInDirection(increaseData, propagationDirection)) {
                int stepX = propagationDirection.getStepX();
                int stepY = propagationDirection.getStepY();
                int stepZ = propagationDirection.getStepZ();
                int toLocalX = localX + stepX;
                int toLocalY = localY + stepY;
                int toLocalZ = localZ + stepZ;
                long toNode = BlockPos.offset(fromNode, stepX, stepY, stepZ);
                boolean sameSection = ((toLocalX | toLocalY | toLocalZ) & ~15) == 0;
                int toLevel;
                if (sameSection) {
                    if (!resolved) {
                        layer = storage.terrium$updatingLayer(fromSection);
                        resolved = true;
                    }

                    if (layer == null) {
                        continue;
                    }

                    toLevel = layer.get(toLocalX, toLocalY, toLocalZ);
                } else {
                    if (!storage.terrium$storing(SectionPos.blockToSection(toNode))) {
                        continue;
                    }

                    toLevel = storage.terrium$getStoredLevel(toNode);
                }

                int maxPossibleNewToLevel = fromLevel - 1;
                if (maxPossibleNewToLevel > toLevel) {
                    int toX = BlockPos.getX(toNode);
                    int toY = BlockPos.getY(toNode);
                    int toZ = BlockPos.getZ(toNode);
                    BlockState toState = reader.terrium$getState(toX, toY, toZ, pos);
                    int newToLevel = fromLevel - this.getOpacity(toState);
                    if (newToLevel > toLevel) {
                        if (fromState == null) {
                            fromState = LightEngine.QueueEntry.isFromEmptyShape(increaseData)
                                ? Blocks.AIR.defaultBlockState()
                                : reader.terrium$getState(fromX, fromY, fromZ, pos);
                        }

                        if (!this.shapeOccludes(fromState, toState, propagationDirection)) {
                            if (sameSection) {
                                if (!writable) {
                                    layer = storage.terrium$layerToWrite(fromSection);
                                    writable = true;
                                }

                                layer.set(toLocalX, toLocalY, toLocalZ, newToLevel);
                                storage.terrium$markAffected(toX, toY, toZ);
                            } else {
                                storage.terrium$setStoredLevel(toNode, newToLevel);
                            }

                            if (newToLevel > 1) {
                                this.enqueueIncrease(
                                    toNode,
                                    LightEngine.QueueEntry.increaseSkipOneDirection(newToLevel, isEmptyShape(toState), propagationDirection.getOpposite())
                                );
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Replaces the vanilla body (kept in place for other mods' injectors): section-local fast path; identical reads, writes and enqueues
     */
    @Inject(method = "propagateDecrease", at = @At("HEAD"), cancellable = true)
    private void terrium$propagateDecrease(final long fromNode, final long decreaseData, final CallbackInfo ci) {
        // Kept tiny so C2 inlines it and the CallbackInfo is scalar-replaced.
        ci.cancel();
        this.terrium$propagateDecreaseFast(fromNode, decreaseData);
    }

    @Unique
    private void terrium$propagateDecreaseFast(final long fromNode, final long decreaseData) {
        int oldFromLevel = LightEngine.QueueEntry.getFromLevel(decreaseData);
        LightStorageFast storage = (LightStorageFast)this.storage;
        LightStateReader reader = (LightStateReader)(Object)this;
        BlockPos.MutableBlockPos pos = this.mutablePos;
        int fromX = BlockPos.getX(fromNode);
        int fromY = BlockPos.getY(fromNode);
        int fromZ = BlockPos.getZ(fromNode);
        int localX = fromX & 15;
        int localY = fromY & 15;
        int localZ = fromZ & 15;
        long fromSection = SectionPos.blockToSection(fromNode);
        DataLayer layer = null;
        boolean resolved = false;
        boolean writable = false;

        for (Direction propagationDirection : PROPAGATION_DIRECTIONS) {
            if (LightEngine.QueueEntry.shouldPropagateInDirection(decreaseData, propagationDirection)) {
                int stepX = propagationDirection.getStepX();
                int stepY = propagationDirection.getStepY();
                int stepZ = propagationDirection.getStepZ();
                int toLocalX = localX + stepX;
                int toLocalY = localY + stepY;
                int toLocalZ = localZ + stepZ;
                long toNode = BlockPos.offset(fromNode, stepX, stepY, stepZ);
                boolean sameSection = ((toLocalX | toLocalY | toLocalZ) & ~15) == 0;
                int toLevel;
                if (sameSection) {
                    if (!resolved) {
                        layer = storage.terrium$updatingLayer(fromSection);
                        resolved = true;
                    }

                    if (layer == null) {
                        continue;
                    }

                    toLevel = layer.get(toLocalX, toLocalY, toLocalZ);
                } else {
                    if (!storage.terrium$storing(SectionPos.blockToSection(toNode))) {
                        continue;
                    }

                    toLevel = storage.terrium$getStoredLevel(toNode);
                }

                if (toLevel != 0) {
                    if (toLevel <= oldFromLevel - 1) {
                        int toX = BlockPos.getX(toNode);
                        int toY = BlockPos.getY(toNode);
                        int toZ = BlockPos.getZ(toNode);
                        BlockState toState = reader.terrium$getState(toX, toY, toZ, pos);
                        int toEmission = this.getEmission(toNode, toState);
                        if (sameSection) {
                            if (!writable) {
                                layer = storage.terrium$layerToWrite(fromSection);
                                writable = true;
                            }

                            layer.set(toLocalX, toLocalY, toLocalZ, 0);
                            storage.terrium$markAffected(toX, toY, toZ);
                        } else {
                            storage.terrium$setStoredLevel(toNode, 0);
                        }

                        if (toEmission < toLevel) {
                            this.enqueueDecrease(toNode, LightEngine.QueueEntry.decreaseSkipOneDirection(toLevel, propagationDirection.getOpposite()));
                        }

                        if (toEmission > 0) {
                            this.enqueueIncrease(toNode, LightEngine.QueueEntry.increaseLightFromEmission(toEmission, isEmptyShape(toState)));
                        }
                    } else {
                        this.enqueueIncrease(toNode, LightEngine.QueueEntry.increaseOnlyOneDirection(toLevel, false, propagationDirection.getOpposite()));
                    }
                }
            }
        }
    }
}
