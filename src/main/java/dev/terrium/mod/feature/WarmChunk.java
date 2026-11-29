package dev.terrium.mod.feature;

import dev.terrium.mod.compat.LoadConflicts;
import dev.terrium.mod.region.ChunkBiomeLists;
import dev.terrium.mod.region.RegionChunks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.SnowAndFreezeFeature;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Proof that {@code SnowAndFreezeFeature.place(level, .., origin)} changes nothing: no column of
 * the chunk can freeze or snow.
 *
 * <p>The feature reads, per column {@code (x, z)} of the chunk at {@code origin}, {@code y =
 * level.getHeight(MOTION_BLOCKING, x, z)}, which on a region is the centre chunk's
 * {@code getFirstAvailable(x & 15, z & 15)} when that heightmap exists, so {@code y <= H =
 * terrium$upperBound()}. It then takes {@code biome = getBiome(topPos)}: the noise biome of a corner of
 * the quart cell of {@code topPos}, read from the corner's own chunk; every corner chunk lies in
 * the 3x3, so the biome is in one of the nine {@code ChunkBiomeLists} sets (each chunk visible at
 * BIOMES and a plain ProtoChunk past it, as {@code BiomeVerdicts.build} requires). For a biome
 * that is warm up to {@code H} at both {@code topPos} and {@code belowPos}, {@code shouldFreeze}
 * returns false at its first test and {@code getPrecipitationAt} is RAIN or NONE, so
 * {@code shouldSnow} is false: the feature writes nothing, draws nothing, and returns true.
 *
 * <p>Warm up to H: temperature modifier NONE (so the adjusted temperature is the base
 * temperature), base temperature {@code >= 0.15F}, and vanilla's own float expression of
 * {@code getHeightAdjustedTemperature} evaluated at {@code y = max(H, snowLevel + 1)} with the
 * noise term at the maximum of {@code TEMPERATURE_NOISE.range()} times 8 is {@code >= 0.15F}. Each
 * float operation there is monotone, so this bounds the temperature of every position at or
 * below {@code H} (positions at or below the snow level have the base temperature).
 *
 * <p>The proof recomputes vanilla's temperature rule instead of calling it, so it holds only while
 * what a warm chunk runs of the methods it stands in for is vanilla's own ({@link VanillaRules});
 * when another mod's code runs on that path, no chunk is proven warm and the feature runs in every
 * chunk, where their code answers as it does without this mod.
 */
public final class WarmChunk {
    private WarmChunk() {
    }

    public static boolean provablyWarm(final WorldGenLevel level, final BlockPos origin) {
        if (!VanillaRules.HOLD || level.getClass() != WorldGenRegion.class) {
            return false;
        }
        RegionChunks region = (RegionChunks) level;
        int cx = region.terrium$centerChunkX();
        int cz = region.terrium$centerChunkZ();
        if (origin.getX() != cx << 4 || origin.getZ() != cz << 4) {
            return false;
        }
        ChunkAccess centre = region.terrium$visibleChunk(cx, cz, ChunkStatus.BIOMES);
        if (centre == null || !ChunkBiomeLists.usable(centre)) {
            return false;
        }
        Heightmap map = centre.heightmaps.get(Heightmap.Types.MOTION_BLOCKING);
        if (map == null) {
            return false;
        }
        int h = ((HeightBound) map).terrium$upperBound();
        int seaLevel = level.getSeaLevel();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess chunk = region.terrium$visibleChunk(cx + dx, cz + dz, ChunkStatus.BIOMES);
                if (chunk == null || !ChunkBiomeLists.usable(chunk)) {
                    return false;
                }
                for (Holder<Biome> holder : ChunkBiomeLists.of(chunk)) {
                    if (!warmUpTo(holder.value(), h, seaLevel)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** True when {@code biome.warmEnoughToRain(pos, seaLevel)} holds for every pos with {@code pos.getY() <= h}. */
    public static boolean warmUpTo(final Biome biome, final int h, final int seaLevel) {
        Biome.ClimateSettings climate = biome.climateSettings;
        if (climate.temperatureModifier() != Biome.TemperatureModifier.NONE) {
            return false;
        }
        float base = biome.getBaseTemperature();
        if (!(base >= 0.15F)) {
            return false;
        }
        int snowLevel = seaLevel + 17;
        if (h > snowLevel) {
            float vMax = Biome.TEMPERATURE_NOISE.range().max() * 8.0F;
            if (!(vMax < Float.POSITIVE_INFINITY)) {
                return false;
            }
            int y = h;
            float t = base - (vMax + y - snowLevel) * 0.05F / 40.0F;
            return t >= 0.15F;
        }
        return true;
    }

    /**
     * Whether a provably warm chunk, run through vanilla's {@code SnowAndFreezeFeature.place}, would
     * run only vanilla's code: the skip then removes nothing another mod does. Decided once, when
     * first read: by then the feature runs, so these classes are loaded and their mixins applied.
     *
     * <p>The warm path. Per column {@code place} calls {@code getHeight}, {@code getBiome},
     * {@code value}, {@code shouldFreeze} and {@code shouldSnow}; in a warm column both return false
     * at their first test ({@code warmEnoughToRain}, {@code getPrecipitationAt}), which reach
     * {@code coldEnoughToSnow}, {@code getTemperature}, {@code getHeightAdjustedTemperature}, the
     * NONE modifier's {@code modifyTemperature} and the classes of {@code TEMPERATURE_NOISE}. What
     * follows those tests runs only in a cold column: {@link #COLD} names, per method, each call vanilla
     * makes there and nowhere on the warm path (Biome.java and SnowAndFreezeFeature.java of the
     * pinned version), the rest of each method being on it.
     *
     * <p>Each other mod's mixin on a guarded class, with the methods it merged and its own class, is
     * {@link LoadConflicts#foreignMixins}. The mixin runs on the warm path when:
     * <ul>
     * <li>it declares a method of a guarded name (an overwrite, with or without the annotation)
     *     other than a {@code Shadow}, unless it is {@link #memoFree}; a merged method of a guarded
     *     name its class does not declare that way counts as such an overwrite;</li>
     * <li>or an annotation's {@code method} selector may name a guarded method, and one of its
     *     {@code at} points is not an {@code INVOKE} of a call {@link #COLD} lists for that method:
     *     an injector at such a call runs only when the call does, in a cold column, where the
     *     feature runs vanilla's body and their handler with it.</li>
     * </ul>
     * A selector that may match more than a plain name, or a {@code target} descriptor, names every
     * guarded method ({@link LoadConflicts#selects}), so each of its points must be cold in every
     * one of them; a point that is not a plain {@code INVOKE} (a {@code shift = BY}, an
     * {@code @Desc} target, a pattern), a mixin whose class cannot be read, and any mixin on the
     * noise classes count as on the path: each only costs the skip, never vanilla's result.
     */
    private static final class VanillaRules {
        /** Calls each guarded method makes only past its warm test; an empty set: all of it is on the warm path. */
        private static final Map<String, Set<String>> BIOME = Map.of(
            "getTemperature", Set.of(),
            "getHeightAdjustedTemperature", Set.of(),
            "warmEnoughToRain", Set.of(),
            "coldEnoughToSnow", Set.of(),
            "getPrecipitationAt", Set.of(),
            "shouldFreeze", Set.of("getY", "isInsideBuildHeight", "getBrightness", "getBlockState", "getFluidState", "is", "getBlock", "isWaterAt", "west", "east", "north", "south"),
            "shouldSnow", Set.of("getY", "isInsideBuildHeight", "getBrightness", "getBlockState", "isAir", "is", "defaultBlockState", "canSurvive"));
        private static final Map<String, Set<String>> FEATURE = Map.of(
            "place", Set.of("setBlock", "defaultBlockState", "getBlockState", "hasProperty", "setValue"));
        private static final Map<String, Set<String>> MODIFIER = Map.of("modifyTemperature", Set.of());

        private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
        private static final String TEMPERATURE_DESC = "(Lnet/minecraft/core/BlockPos;I)F";

        /** Declared after the tables {@link #decide} reads: static fields initialise in textual order. */
        static final boolean HOLD = decide();

        private VanillaRules() {
        }

        private static boolean decide() {
            try {
                return untouched(Biome.class, BIOME)
                    && untouched(Biome.TemperatureModifier.NONE.getClass(), MODIFIER)
                    && untouched(SnowAndFreezeFeature.class, FEATURE)
                    && LoadConflicts.alone(SimplexNoise.class)
                    && LoadConflicts.alone(GradientNoise.class);
            } catch (RuntimeException | LinkageError e) {
                // A target or mixin that cannot be inspected is not known to be vanilla's.
                return false;
            }
        }

        /** True when no other mod's mixin runs on the warm path of {@code guarded} in {@code type}. */
        private static boolean untouched(final Class<?> type, final Map<String, Set<String>> guarded) {
            for (LoadConflicts.Foreign mixin : LoadConflicts.foreignMixins(type)) {
                Set<String> overwrites = new HashSet<>(mixin.merged());
                overwrites.retainAll(guarded.keySet());
                if (onWarmPath(mixin.node(), guarded, overwrites)) {
                    return false;
                }
            }
            return true;
        }

        /** {@code overwrites}: the guarded names this mixin merged a method of that name into the target under. */
        private static boolean onWarmPath(final ClassNode mixin, final Map<String, Set<String>> guarded, final Set<String> overwrites) {
            if (mixin == null) {
                return true;
            }
            Set<String> declared = new HashSet<>();
            for (MethodNode method : mixin.methods) {
                if (guarded.containsKey(method.name)) {
                    if (!shadow(method) && !memoFree(method)) {
                        return true;
                    }
                    declared.add(method.name);
                }
                if (selects(method.visibleAnnotations, guarded) || selects(method.invisibleAnnotations, guarded)) {
                    return true;
                }
            }
            return !declared.containsAll(overwrites);
        }

        private static boolean shadow(final MethodNode method) {
            return has(method.visibleAnnotations, SHADOW) || has(method.invisibleAnnotations, SHADOW);
        }

        private static boolean has(final List<AnnotationNode> annotations, final String desc) {
            if (annotations != null) {
                for (AnnotationNode annotation : annotations) {
                    if (desc.equals(annotation.desc)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * True for a {@code getTemperature(BlockPos, int)} whose body is {@code return
         * this.getHeightAdjustedTemperature(pos, seaLevel)}: vanilla's method keeps that value in a
         * per-thread cache, so this one returns what vanilla's does, from the method the proof
         * bounds, and without the cache the skip leaves unfilled.
         */
        private static boolean memoFree(final MethodNode method) {
            if (!"getTemperature".equals(method.name) || !TEMPERATURE_DESC.equals(method.desc) || (method.access & Opcodes.ACC_STATIC) != 0) {
                return false;
            }
            List<AbstractInsnNode> code = new ArrayList<>();
            for (AbstractInsnNode insn : method.instructions) {
                if (insn.getOpcode() >= 0) {
                    code.add(insn);
                }
            }
            return code.size() == 5
                && load(code.get(0), Opcodes.ALOAD, 0)
                && load(code.get(1), Opcodes.ALOAD, 1)
                && load(code.get(2), Opcodes.ILOAD, 2)
                && code.get(3) instanceof MethodInsnNode call
                && (call.getOpcode() == Opcodes.INVOKEVIRTUAL || call.getOpcode() == Opcodes.INVOKESPECIAL)
                && "getHeightAdjustedTemperature".equals(call.name)
                && TEMPERATURE_DESC.equals(call.desc)
                && code.get(4).getOpcode() == Opcodes.FRETURN;
        }

        private static boolean load(final AbstractInsnNode insn, final int opcode, final int slot) {
            return insn instanceof VarInsnNode load && load.getOpcode() == opcode && load.var == slot;
        }

        /** Whether an annotation may put a handler on the warm path of a guarded method. */
        private static boolean selects(final List<AnnotationNode> annotations, final Map<String, Set<String>> guarded) {
            if (annotations == null) {
                return false;
            }
            for (AnnotationNode annotation : annotations) {
                List<Object> points = points(annotation);
                for (Map.Entry<String, Set<String>> method : guarded.entrySet()) {
                    if (LoadConflicts.selects(annotation, method.getKey()) && (points.isEmpty() || !cold(points, method.getValue()))) {
                        return true;
                    }
                }
            }
            return false;
        }

        /** The {@code at} points of an annotation; empty when it has none. */
        private static List<Object> points(final AnnotationNode annotation) {
            List<Object> values = annotation.values == null ? List.of() : annotation.values;
            for (int i = 0; i + 1 < values.size(); i += 2) {
                if ("at".equals(values.get(i))) {
                    Object value = values.get(i + 1);
                    return value instanceof List<?> list ? List.copyOf(list) : List.of(value);
                }
            }
            return List.of();
        }

        /** True when every point is an {@code INVOKE} of a call in {@code calls}, unshifted or shifted by one instruction. */
        private static boolean cold(final List<Object> points, final Set<String> calls) {
            for (Object point : points) {
                if (!(point instanceof AnnotationNode at) || at.values == null) {
                    return false;
                }
                String kind = null;
                String callee = null;
                for (int i = 0; i + 1 < at.values.size(); i += 2) {
                    Object key = at.values.get(i);
                    Object value = at.values.get(i + 1);
                    switch (String.valueOf(key)) {
                        case "value" -> kind = value instanceof String text ? text : null;
                        case "target" -> callee = value instanceof String text ? callee(text) : null;
                        case "shift" -> {
                            if (!(value instanceof String[] shift) || shift.length != 2 || "BY".equals(shift[1])) {
                                return false;
                            }
                        }
                        case "desc" -> {
                            return false;
                        }
                        default -> {
                        }
                    }
                }
                if (!("INVOKE".equals(kind) || "INVOKE_ASSIGN".equals(kind)) || callee == null || !calls.contains(callee)) {
                    return false;
                }
            }
            return true;
        }

        /** The method name of an {@code INVOKE} target ({@code Lowner;name(desc)}, {@code owner.name}, {@code name}); {@code null} when it is not a plain name. */
        private static String callee(final String target) {
            String text = target.strip();
            int paren = text.indexOf('(');
            String head = paren < 0 ? text : text.substring(0, paren);
            int semicolon = head.lastIndexOf(';');
            String name = semicolon >= 0 ? head.substring(semicolon + 1) : head.substring(head.lastIndexOf('.') + 1);
            if (name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0))) {
                return null;
            }
            for (int i = 1; i < name.length(); i++) {
                if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                    return null;
                }
            }
            return name;
        }
    }
}
