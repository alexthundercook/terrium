package dev.terrium.mod.material;

import dev.terrium.mod.TerriumMod;
import dev.terrium.mod.compat.LoadConflicts;
import dev.terrium.mod.config.TerriumConfig;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.service.MixinService;

/**
 * How much of {@code MaterialSystem.buildSurface} this mod runs in place of vanilla's code, given
 * the other mods' mixins on {@link MaterialSystem}, {@link MaterialRuleContext} and the
 * {@code BlockColumn} of {@code buildSurface}.
 *
 * <ul>
 *   <li>{@link #WHOLE}: none of the class, its rule context and its {@code BlockColumn} carries
 *       another mod's mixin. This mod's replacement runs
 *       instead of vanilla's whole body, on the terrain {@code TerrainBuffer} defers.</li>
 *   <li>{@link #COLUMNS}: every other mod's handler in {@code buildSurface} sits outside its
 *       per-block walk (the {@code for y} loop of each column), or the other mods' mixins are on
 *       {@code MaterialRuleContext} or on other methods of {@code MaterialSystem} only. Vanilla's
 *       body runs, with their handlers, and this mod walks each column at the point where
 *       vanilla's walk begins. Terrain is not deferred: their code may read the chunk.</li>
 *   <li>{@link #VANILLA}: some handler is in the walk, or cannot be placed, or another mod's
 *       mixin is on the {@code BlockColumn} of {@code buildSurface}, or the surface group is
 *       switched off ({@link TerriumConfig}). Vanilla's body runs alone.</li>
 * </ul>
 *
 * <p>The walk reads blocks only through {@code BlockColumn.getBlock}, {@code BlockState.isAir},
 * {@code getFluidState}, {@code FluidState.isEmpty} and {@code isStone}, and calls only
 * {@code MaterialRuleContext.updateY}, {@code RuleEvaluator.tryApply} and
 * {@code BlockColumn.setBlock}. Its bound is {@code ChunkAccess.getMinY}, where this mod's
 * walk replaces it. It stores only {@code int}s and {@code BlockState}s, and loads those and the
 * {@code BlockColumn}, the {@code MaterialRuleContext} and the {@code RuleEvaluator}. A handler
 * is in the walk when its point may be one of those calls, a store or load of one of those
 * types, or anything else this class does not know to lie outside it (a constant, a field, a
 * jump, an expression). {@code HEAD}, {@code RETURN}, {@code TAIL}, a call outside the walk, a
 * store of another type (the rule context's, say, which only the prologue stores) and a
 * whole-method wrap are outside. A handler outside the walk is still taken as in it when it
 * captures a local of a type the walk's state has ({@code int}, {@code BlockState},
 * {@code BlockPos}, or one it cannot tell), unless it takes the arguments only or names only
 * locals the walk leaves alone ({@code blockX}, say): this mod's walk returns an {@code endY} past the
 * column and leaves vanilla's walk locals ({@code stoneAboveDepth}, {@code waterHeight},
 * {@code nextCeilingStoneY}, the column position's Y) as the prologue set them.
 * {@code isStone} is the walk's own: this mod's walk classifies stone itself and never calls it,
 * so any handler in it, at any point, is in the walk. The other methods of the class (the
 * extensions, the gradients, {@code getBand}) run as vanilla's body calls them; {@link #BAND}
 * says whether this mod's {@code getBand} stands in for vanilla's.
 *
 * <p>Read from what Mixin leaves observable, as {@code WarmChunk} reads it: the
 * {@link MixinMerged} annotation on every method a mixin merges names the mixin, whose own class
 * is then read. A mixin whose class cannot be read, a selector that may match more than a plain
 * name, or an overwrite of {@code buildSurface} or {@code isStone} (a method of its name that is
 * not a shadow) makes the pass {@link #VANILLA}. Decided once,
 * when this class initialises: reflecting on {@code MaterialSystem} loads it through Mixin, so
 * every mixin of the class has been applied.
 */
public enum SurfacePass {
    WHOLE,
    COLUMNS,
    VANILLA;

    /** The surface pass for this JVM's mods. */
    public static final SurfacePass MODE;

    /** True when this mod's {@code getBand} stands in for vanilla's: no other mod's handler may be in it. */
    public static final boolean BAND;

    private static final String BUILD_SURFACE = "buildSurface";
    private static final String GET_BAND = "getBand";
    private static final String IS_STONE = "isStone";

    /** Methods the walk calls, and its bound. */
    private static final Set<String> WALK_CALLS = Set.of(
        "getBlock", "isAir", "getFluidState", "isEmpty", "isStone", "updateY", "tryApply", "setBlock", "getMinY"
    );

    /**
     * Names of the locals of {@code buildSurface} this mod's walk leaves other than vanilla's walk
     * would: its loop's and its state's, and the column position it reads and writes through.
     */
    private static final Set<String> WALK_LOCALS = Set.of(
        "endY", "y", "old", "state", "lookaheadY", "nextState", "stoneAboveDepth", "stoneBelowDepth",
        "waterHeight", "nextCeilingStoneY", "columnPos"
    );

    /** Types of the locals the walk stores. */
    private static final Set<String> WALK_STORES = Set.of(
        "I",
        "Lnet/minecraft/world/level/block/state/BlockState;"
    );

    /** Types of the locals the walk loads: its own, and those it reads from. */
    private static final Set<String> WALK_LOADS = Set.of(
        "I",
        "Lnet/minecraft/world/level/block/state/BlockState;",
        "Lnet/minecraft/world/level/chunk/BlockColumn;",
        "Lnet/minecraft/world/level/levelgen/material/MaterialRuleContext;",
        "Lnet/minecraft/world/level/levelgen/material/rule/RuleEvaluator;"
    );

    private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
    private static final String MODIFY_VARIABLE = "Lorg/spongepowered/asm/mixin/injection/ModifyVariable;";
    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String LOCAL = "Lcom/llamalad7/mixinextras/sugar/Local;";
    private static final String LOCAL_REF_PREFIX = "Lcom/llamalad7/mixinextras/sugar/ref/";

    static {
        // With the surface group switched off none of this mod's surface code is applied: vanilla's
        // buildSurface runs alone and must read real sections, so terrain is never deferred for it.
        boolean surfaceOn = TerriumConfig.on(TerriumConfig.Group.SURFACE);
        SurfacePass mode = VANILLA;
        boolean band = false;
        Set<String> foreign = Set.of();
        if (surfaceOn) {
            try {
                foreign = foreignMixins(MaterialSystem.class);
                if (foreign.isEmpty()) {
                    mode = LoadConflicts.alone(MaterialRuleContext.class) ? WHOLE : COLUMNS;
                    band = true;
                } else {
                    mode = COLUMNS;
                    band = true;
                    for (String mixin : foreign) {
                        Reach reach = reach(mixin);
                        if (reach.walk) {
                            mode = VANILLA;
                        }
                        if (reach.band) {
                            band = false;
                        }
                    }
                }
                if (!columnAlone()) {
                    mode = VANILLA;
                }
            } catch (RuntimeException | LinkageError e) {
                // A class or mixin that cannot be inspected is not known to leave the walk alone.
                mode = VANILLA;
                band = false;
                TerriumMod.LOG.warn("terrium: the other mods' mixins on MaterialSystem cannot be inspected; vanilla's surface pass runs", e);
            }
        }
        MODE = mode;
        // getBand's replacement computes vanilla's band from the same noise, whichever walk runs
        BAND = band;
        if (surfaceOn && mode != WHOLE) {
            TerriumMod.LOG.info("terrium: surface pass {}, getBand replaced: {}; other mods' mixins on MaterialSystem: {}", mode, BAND, foreign);
        }
    }

    /** What one mixin's handlers reach: the walk of {@code buildSurface}, {@code getBand}. */
    private record Reach(boolean walk, boolean band) {
        static final Reach ALL = new Reach(true, true);
    }

    /**
     * True when no other mod's mixin is on the {@code BlockColumn} {@code buildSurface} reads and
     * writes through: this mod's walks never call it, so a handler there is in the walk.
     */
    private static boolean columnAlone() {
        for (Class<?> member : MaterialSystem.class.getNestMembers()) {
            if (BlockColumn.class.isAssignableFrom(member) && !LoadConflicts.alone(member)) {
                return false;
            }
        }
        return true;
    }

    /** Names of the other mods' mixins with a method merged into {@code target}. */
    private static Set<String> foreignMixins(final Class<?> target) {
        Set<String> foreign = new LinkedHashSet<>();
        for (Method method : target.getDeclaredMethods()) {
            MixinMerged merged = method.getAnnotation(MixinMerged.class);
            if (merged != null && !LoadConflicts.ours(merged.mixin())) {
                foreign.add(merged.mixin());
            }
        }
        return foreign;
    }

    private static Reach reach(final String mixin) {
        ClassNode node;
        try {
            node = MixinService.getService().getBytecodeProvider().getClassNode(mixin, false);
        } catch (ClassNotFoundException | IOException e) {
            return Reach.ALL;
        }
        if (node == null || node.methods == null) {
            return Reach.ALL;
        }

        boolean walk = false;
        boolean band = false;
        for (MethodNode method : node.methods) {
            // a method of the target's name that is not a shadow overwrites it, annotated or not
            // isStone is the walk's own lookahead test, which the column walk does not call
            if ((BUILD_SURFACE.equals(method.name) || IS_STONE.equals(method.name)) && !has(method, SHADOW)) {
                walk = true;
            }
            if (GET_BAND.equals(method.name) && !has(method, SHADOW)) {
                band = true;
            }
            for (List<AnnotationNode> annotations : List.of(listOrEmpty(method.visibleAnnotations), listOrEmpty(method.invisibleAnnotations))) {
                for (AnnotationNode annotation : annotations) {
                    Selects selects = selects(annotation);
                    if (selects.band) {
                        band = true;
                    }
                    if (selects.stone || (selects.buildSurface && (inWalk(annotation, method) || readsWalkLocals(annotation, method)))) {
                        walk = true;
                    }
                }
            }
        }
        return new Reach(walk, band);
    }

    /** Which of {@code buildSurface}, {@code getBand} and {@code isStone} an annotation's selectors may name. */
    private record Selects(boolean buildSurface, boolean band, boolean stone) {
    }

    private static Selects selects(final AnnotationNode annotation) {
        boolean buildSurface = false;
        boolean band = false;
        boolean stone = false;
        List<Object> values = annotation.values;
        if (values == null) {
            return new Selects(false, false, false);
        }
        for (int i = 0; i + 1 < values.size(); i += 2) {
            Object key = values.get(i);
            Object value = values.get(i + 1);
            if ("target".equals(key) && !(value instanceof String)) {
                // a @Desc target: any method
                return new Selects(true, true, true);
            }
            if ("method".equals(key)) {
                for (Object selector : value instanceof List<?> list ? list : List.of(value)) {
                    if (!(selector instanceof String text)) {
                        return new Selects(true, true, true);
                    }
                    buildSurface |= mayName(text, BUILD_SURFACE);
                    band |= mayName(text, GET_BAND);
                    stone |= mayName(text, IS_STONE);
                }
            }
        }
        return new Selects(buildSurface, band, stone);
    }

    /**
     * Whether the method selector {@code text} may name {@code name}: it contains it, or it is not
     * a plain name, optionally after an owner and before a descriptor ({@code name},
     * {@code Lowner;name(desc)}); a pattern, a wildcard or a descriptor alone may match any method.
     */
    private static boolean mayName(final String text, final String name) {
        if (text.contains(name)) {
            return true;
        }
        String selector = text.strip();
        int start = selector.startsWith("L") ? selector.indexOf(';') + 1 : 0;
        int end = start;
        while (end < selector.length() && (Character.isJavaIdentifierPart(selector.charAt(end)) || selector.charAt(end) == '<' || selector.charAt(end) == '>')) {
            end++;
        }
        return end == start || (end < selector.length() && selector.charAt(end) != '(');
    }

    /**
     * Whether an injector into {@code buildSurface} may read or write a local the walk leaves
     * other than vanilla's walk would: a captured local of a type the walk's state has (an
     * {@code int}, a {@code BlockState}, a {@code BlockPos}) or one this class cannot tell, by a
     * {@code Local} parameter, a local-capturing {@code Inject} or a {@code ModifyVariable}.
     */
    private static boolean readsWalkLocals(final AnnotationNode annotation, final MethodNode handler) {
        Object locals = value(annotation, "locals");
        if (locals != null && !(locals instanceof String[] capture && capture.length == 2 && "NO_CAPTURE".equals(capture[1]))) {
            return true;
        }
        if (MODIFY_VARIABLE.equals(annotation.desc) && mayBeWalkLocal(annotation, Type.getReturnType(handler.desc))) {
            return true;
        }
        Type[] arguments = Type.getArgumentTypes(handler.desc);
        for (List<List<AnnotationNode>> parameters : List.of(parametersOrEmpty(handler.visibleParameterAnnotations), parametersOrEmpty(handler.invisibleParameterAnnotations))) {
            for (int i = 0; i < parameters.size() && i < arguments.length; i++) {
                for (AnnotationNode parameter : listOrEmpty(parameters.get(i))) {
                    if (LOCAL.equals(parameter.desc) && mayBeWalkLocal(parameter, arguments[i])) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Whether the local a {@code Local} or {@code ModifyVariable} of type {@code type} captures may
     * be one the walk leaves other than vanilla's would: not when it takes the method's arguments
     * only, or names only locals outside {@link #WALK_LOCALS}.
     */
    private static boolean mayBeWalkLocal(final AnnotationNode capture, final Type type) {
        if (Boolean.TRUE.equals(value(capture, "argsOnly"))) {
            return false;
        }
        if (value(capture, "name") instanceof List<?> names && !names.isEmpty()) {
            for (Object name : names) {
                if (!(name instanceof String text) || WALK_LOCALS.contains(text)) {
                    return true;
                }
            }
            return false;
        }
        return walkLocalType(type);
    }

    /** Whether a captured local of type {@code type} may be one of the walk's (a reference to one included). */
    private static boolean walkLocalType(final Type type) {
        String descriptor = type.getDescriptor();
        return !descriptor.startsWith("L")
            || descriptor.startsWith(LOCAL_REF_PREFIX)
            || descriptor.equals("Lnet/minecraft/world/level/block/state/BlockState;")
            || descriptor.equals("Lnet/minecraft/core/BlockPos;")
            || descriptor.equals("Lnet/minecraft/core/BlockPos$MutableBlockPos;")
            || descriptor.equals("Ljava/lang/Object;");
    }

    /** Whether an injector into {@code buildSurface} may run in its walk (see the class comment). */
    private static boolean inWalk(final AnnotationNode annotation, final MethodNode handler) {
        if (WRAP_METHOD.equals(annotation.desc)) {
            return false;
        }
        Object at = value(annotation, "at");
        if (at == null) {
            return true;
        }
        for (Object point : at instanceof List<?> list ? list : List.of(at)) {
            if (!(point instanceof AnnotationNode node) || inWalk(node, annotation, handler)) {
                return true;
            }
        }
        return false;
    }

    private static boolean inWalk(final AnnotationNode at, final AnnotationNode annotation, final MethodNode handler) {
        if (!(value(at, "value") instanceof String kind)) {
            return true;
        }
        switch (kind) {
            case "HEAD", "RETURN", "TAIL" -> {
                return false;
            }
            case "INVOKE", "INVOKE_ASSIGN" -> {
                if (!(value(at, "target") instanceof String target)) {
                    return true;
                }
                int open = target.indexOf('(');
                int start = target.lastIndexOf(';', open < 0 ? target.length() : open) + 1;
                String name = target.substring(start, open < 0 ? target.length() : open);
                return name.isEmpty() || WALK_CALLS.contains(name);
            }
            case "STORE", "LOAD" -> {
                if (!MODIFY_VARIABLE.equals(annotation.desc)) {
                    return true;
                }
                // a primitive other than int, or an array, is not known to lie outside the walk
                String type = Type.getReturnType(handler.desc).getDescriptor();
                return ("STORE".equals(kind) ? WALK_STORES : WALK_LOADS).contains(type) || !type.startsWith("L");
            }
            default -> {
                return true;
            }
        }
    }

    private static Object value(final AnnotationNode annotation, final String key) {
        List<Object> values = annotation.values;
        if (values == null) {
            return null;
        }
        for (int i = 0; i + 1 < values.size(); i += 2) {
            if (key.equals(values.get(i))) {
                return values.get(i + 1);
            }
        }
        return null;
    }

    private static boolean has(final MethodNode method, final String desc) {
        for (List<AnnotationNode> annotations : List.of(listOrEmpty(method.visibleAnnotations), listOrEmpty(method.invisibleAnnotations))) {
            for (AnnotationNode annotation : annotations) {
                if (desc.equals(annotation.desc)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<List<AnnotationNode>> parametersOrEmpty(final List<AnnotationNode> @Nullable [] parameters) {
        return parameters == null ? List.of() : Arrays.asList(parameters);
    }

    private static List<AnnotationNode> listOrEmpty(final @Nullable List<AnnotationNode> annotations) {
        return annotations == null ? List.of() : annotations;
    }
}
