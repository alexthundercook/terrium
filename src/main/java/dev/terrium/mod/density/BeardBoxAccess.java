package dev.terrium.mod.density;

import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

/** Read access to {@code Beardifier.affectedBox} (implemented by {@code BeardifierMixin}). */
public interface BeardBoxAccess {
    @Nullable BoundingBox terrium$affectedBox();
}
