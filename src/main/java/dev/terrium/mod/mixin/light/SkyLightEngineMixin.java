package dev.terrium.mod.mixin.light;

import dev.terrium.mod.light.LightStateReader;
import dev.terrium.mod.light.LightStorageFast;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightEngine;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Sky light propagation with a section-local fast path.
 *
 * <p>Per direction, when {@code toNode} lies in {@code fromNode}'s section, the section's
 * updating {@code DataLayer} (resolved once per call, and re-resolved through vanilla's
 * copy-on-first-write on the first write) is indexed directly; block states come from
 * {@link LightStateReader}. Every other neighbour runs the vanilla statements. Same
 * enqueues, same order, same entry bits, same levels.
 *
 * <p>Why a cached layer stays right within one call: the map entry for {@code fromSec}
 * is only replaced by {@code copyDataLayer}/{@code getDataLayerToWrite} when
 * {@code changedSections.add(fromSec)} succeeds (done by {@code terrium$layerToWrite}, after
 * which the reference is the new copy) or by {@code markNewInconsistencies}, which does
 * not run during propagation; vanilla writes in this call touch other sections only
 * (cross-section neighbours, and {@code propagateFromEmptySections}, which writes in the
 * neighbour column). {@code propagateFromEmptySections} is a no-op for a same-section
 * neighbour: {@code crossedSectionEdge} is true only when the step left the section.
 */
@Mixin(SkyLightEngine.class)
@SuppressWarnings({"rawtypes", "unchecked"}) // reason: raw LightEngine supertype, whose storage type arguments are not visible here; storage is only used through its LightStorageFast cast
abstract class SkyLightEngineMixin extends LightEngine {
    @Shadow @Final private BlockPos.MutableBlockPos mutablePos;

    protected SkyLightEngineMixin() {
        super(null, null);
    }

    @Shadow
    private int countEmptySectionsBelowIfAtBorder(final long blockNode) {
        throw new AssertionError();
    }

    @Shadow
    private void propagateFromEmptySections(
        final long toNode, final Direction propagationDirection, final int toLevel, final boolean increase, final int emptySectionsBelow
    ) {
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
        int emptySectionsBelow = this.countEmptySectionsBelowIfAtBorder(fromNode);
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
                if (((toLocalX | toLocalY | toLocalZ) & ~15) == 0) {
                    if (!resolved) {
                        layer = storage.terrium$updatingLayer(fromSection);
                        resolved = true;
                    }

                    if (layer != null) {
                        int toLevel = layer.get(toLocalX, toLocalY, toLocalZ);
                        int maxPossibleNewToLevel = fromLevel - 1;
                        if (maxPossibleNewToLevel > toLevel) {
                            int toX = fromX + stepX;
                            int toY = fromY + stepY;
                            int toZ = fromZ + stepZ;
                            BlockState toState = reader.terrium$getState(toX, toY, toZ, pos);
                            int newToLevel = fromLevel - this.getOpacity(toState);
                            if (newToLevel > toLevel) {
                                if (fromState == null) {
                                    fromState = LightEngine.QueueEntry.isFromEmptyShape(increaseData)
                                        ? Blocks.AIR.defaultBlockState()
                                        : reader.terrium$getState(fromX, fromY, fromZ, pos);
                                }

                                if (!this.shapeOccludes(fromState, toState, propagationDirection)) {
                                    if (!writable) {
                                        layer = storage.terrium$layerToWrite(fromSection);
                                        writable = true;
                                    }

                                    layer.set(toLocalX, toLocalY, toLocalZ, newToLevel);
                                    storage.terrium$markAffected(toX, toY, toZ);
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
                } else if (storage.terrium$storing(SectionPos.blockToSection(toNode))) {
                    int toLevel = storage.terrium$getStoredLevel(toNode);
                    int maxPossibleNewToLevel = fromLevel - 1;
                    if (maxPossibleNewToLevel > toLevel) {
                        BlockState toState = reader.terrium$getState(BlockPos.getX(toNode), BlockPos.getY(toNode), BlockPos.getZ(toNode), pos);
                        int newToLevel = fromLevel - this.getOpacity(toState);
                        if (newToLevel > toLevel) {
                            if (fromState == null) {
                                fromState = LightEngine.QueueEntry.isFromEmptyShape(increaseData)
                                    ? Blocks.AIR.defaultBlockState()
                                    : reader.terrium$getState(fromX, fromY, fromZ, pos);
                            }

                            if (!this.shapeOccludes(fromState, toState, propagationDirection)) {
                                storage.terrium$setStoredLevel(toNode, newToLevel);
                                if (newToLevel > 1) {
                                    this.enqueueIncrease(
                                        toNode,
                                        LightEngine.QueueEntry.increaseSkipOneDirection(newToLevel, isEmptyShape(toState), propagationDirection.getOpposite())
                                    );
                                }

                                this.propagateFromEmptySections(toNode, propagationDirection, newToLevel, true, emptySectionsBelow);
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
        int emptySectionsBelow = this.countEmptySectionsBelowIfAtBorder(fromNode);
        int oldFromLevel = LightEngine.QueueEntry.getFromLevel(decreaseData);
        LightStorageFast storage = (LightStorageFast)this.storage;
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
                if (((toLocalX | toLocalY | toLocalZ) & ~15) == 0) {
                    if (!resolved) {
                        layer = storage.terrium$updatingLayer(fromSection);
                        resolved = true;
                    }

                    if (layer != null) {
                        int toLevel = layer.get(toLocalX, toLocalY, toLocalZ);
                        if (toLevel != 0) {
                            if (toLevel <= oldFromLevel - 1) {
                                if (!writable) {
                                    layer = storage.terrium$layerToWrite(fromSection);
                                    writable = true;
                                }

                                layer.set(toLocalX, toLocalY, toLocalZ, 0);
                                storage.terrium$markAffected(fromX + stepX, fromY + stepY, fromZ + stepZ);
                                this.enqueueDecrease(toNode, LightEngine.QueueEntry.decreaseSkipOneDirection(toLevel, propagationDirection.getOpposite()));
                            } else {
                                this.enqueueIncrease(toNode, LightEngine.QueueEntry.increaseOnlyOneDirection(toLevel, false, propagationDirection.getOpposite()));
                            }
                        }
                    }
                } else if (storage.terrium$storing(SectionPos.blockToSection(toNode))) {
                    int toLevel = storage.terrium$getStoredLevel(toNode);
                    if (toLevel != 0) {
                        if (toLevel <= oldFromLevel - 1) {
                            storage.terrium$setStoredLevel(toNode, 0);
                            this.enqueueDecrease(toNode, LightEngine.QueueEntry.decreaseSkipOneDirection(toLevel, propagationDirection.getOpposite()));
                            this.propagateFromEmptySections(toNode, propagationDirection, toLevel, false, emptySectionsBelow);
                        } else {
                            this.enqueueIncrease(toNode, LightEngine.QueueEntry.increaseOnlyOneDirection(toLevel, false, propagationDirection.getOpposite()));
                        }
                    }
                }
            }
        }
    }
}
