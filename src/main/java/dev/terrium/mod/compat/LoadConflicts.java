package dev.terrium.mod.compat;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.service.MixinService;

/**
 * Whether another mod's mixin handlers sit on a class that one of ours replaces a method of.
 *
 * <p>Mixin marks every method it merges into a target class (overwrites, injector handlers,
 * unique methods) with {@link MixinMerged}, naming the mixin it came from. A merged method
 * whose mixin is not in this mod's package is another mod's code on that class. Where such
 * code may hook the method we would replace, our handler runs vanilla's body instead, so their
 * hooks run exactly as they do without this mod. The answer is fixed once the class is defined
 * (every mixin is applied before the class loads), so callers read it once, in a static final.
 *
 * <p>{@link #foreignMixins} and {@link #reach} also read each such mixin's own class as compiled, before
 * any transformer, for the methods its annotations select. A selector that may match more than a
 * plain name (a pattern, a wildcard, a {@code target} descriptor) and a mixin whose class cannot be
 * read count as selecting the method: each only costs our replacement, never vanilla's result.
 */
public final class LoadConflicts {
    /**
     * The class-name prefix of a mixin that is ours: this mod's package, and the package of the
     * instrumentation mod its development servers load beside it, never present in production. A
     * mixin of either is not another mod's code.
     */
    private static final String OWN_MIXIN_PREFIX = "dev.terrium.";

    /** Injectors that run only before the method's first instruction or at its returns, or around the whole method. */
    private static final Set<String> BOUNDARY_INJECTORS = Set.of(
        "Lorg/spongepowered/asm/mixin/injection/Inject;",
        "Lcom/llamalad7/mixinextras/injector/ModifyReturnValue;",
        "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;"
    );

    /** {@code @At} values outside a method's body: its entry and its returns. */
    private static final Set<String> BOUNDARY_POINTS = Set.of("HEAD", "RETURN", "TAIL");

    private LoadConflicts() {
    }

    /** How far other mods' injectors into one method reach, from none to its body. */
    public enum Reach {
        /** No foreign injector selects the method. */
        NONE,
        /**
         * Every foreign injector of the method runs at its HEAD, RETURN or TAIL, or wraps the whole
         * method: it sees the method's arguments, its result and its other effects, never the
         * instructions between.
         */
        BOUNDARY,
        /** A foreign injector selects a point inside the method's body, or may (see the class comment). */
        BODY
    }

    /** True when {@code mixin}, a mixin's class name, starts with {@code OWN_MIXIN_PREFIX}: the mixin is ours. */
    public static boolean ours(final String mixin) {
        return mixin.startsWith(OWN_MIXIN_PREFIX);
    }

    /** True when every mixin-merged method of {@code target} comes from this mod. */
    public static boolean alone(final Class<?> target) {
        return foreign(target).isEmpty();
    }

    /**
     * True when a mixin-merged method of {@code target} from another mod is named {@code name}
     * (an overwrite of that method) or takes a parameter of type {@code argument}. Where
     * {@code argument} occurs in {@code target} only as an argument of the method {@code name},
     * a handler taking one is an injector into that method: an {@code Inject} or a
     * {@code ModifyArg} with the method's arguments, or a wrapper of a call on that argument.
     * A handler inside the method that takes no such parameter is not seen; there the caller keeps
     * its replacement, as it does when no other mod is loaded.
     */
    public static boolean hooks(final Class<?> target, final String name, final Class<?> argument) {
        for (Method method : target.getDeclaredMethods()) {
            MixinMerged merged = method.getAnnotation(MixinMerged.class);
            if (merged == null || ours(merged.mixin())) {
                continue;
            }

            if (method.getName().equals(name)) {
                return true;
            }

            for (Class<?> parameter : method.getParameterTypes()) {
                if (parameter == argument) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Another mod's mixin merged into a class: its name, the names of the class's methods it merged
     * (each handler, each overwrite under the name it replaces), and its own class as compiled,
     * before any transformer, {@code null} when it cannot be read.
     */
    public record Foreign(String mixin, Set<String> merged, ClassNode node) {
    }

    /** The other mods' mixins merged into {@code target}, each read once. */
    public static List<Foreign> foreignMixins(final Class<?> target) {
        List<Foreign> mixins = new ArrayList<>();
        for (Map.Entry<String, Set<String>> mixin : foreign(target).entrySet()) {
            mixins.add(new Foreign(mixin.getKey(), Set.copyOf(mixin.getValue()), mixinClass(mixin.getKey())));
        }

        return mixins;
    }

    /**
     * Whether {@code annotation}'s method selector may name the method {@code name}: a
     * {@code method} selector that may (see the class comment), one that is not a string, or a
     * {@code target} descriptor, which may name any method.
     */
    public static boolean selects(final AnnotationNode annotation, final String name) {
        List<Object> values = annotation.values == null ? List.of() : annotation.values;
        for (int i = 0; i + 1 < values.size(); i += 2) {
            Object key = values.get(i);
            Object value = values.get(i + 1);
            if ("target".equals(key) && !(value instanceof String)) {
                return true;
            }

            if ("method".equals(key)) {
                for (Object selector : value instanceof List<?> list ? list : List.of(value)) {
                    if (!(selector instanceof String text) || names(text, name)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /**
     * How far other mods' injectors into the method {@code name} of {@code target} reach. An
     * overwrite of it is not an injector and is not counted: where a caller of this skips the
     * method, it skips an overwrite as it skips vanilla's body.
     */
    public static Reach reach(final Class<?> target, final String name) {
        Reach reach = Reach.NONE;
        for (Foreign mixin : foreignMixins(target)) {
            ClassNode node = mixin.node();
            if (node == null) {
                return Reach.BODY;
            }

            for (MethodNode method : node.methods) {
                for (List<AnnotationNode> annotations : Arrays.asList(method.visibleAnnotations, method.invisibleAnnotations)) {
                    if (annotations == null) {
                        continue;
                    }

                    for (AnnotationNode annotation : annotations) {
                        if (!selects(annotation, name)) {
                            continue;
                        }

                        if (!boundary(annotation)) {
                            return Reach.BODY;
                        }

                        reach = Reach.BOUNDARY;
                    }
                }
            }
        }

        return reach;
    }

    /** The other mods' mixins merged into {@code target}, by class name, each with the names of the methods it merged. */
    private static Map<String, Set<String>> foreign(final Class<?> target) {
        Map<String, Set<String>> mixins = new LinkedHashMap<>();
        for (Method method : target.getDeclaredMethods()) {
            MixinMerged merged = method.getAnnotation(MixinMerged.class);
            if (merged != null && !ours(merged.mixin())) {
                mixins.computeIfAbsent(merged.mixin(), mixin -> new LinkedHashSet<>()).add(method.getName());
            }
        }

        return mixins;
    }

    /** The mixin's own class as compiled, before any transformer; {@code null} when it cannot be read. */
    private static ClassNode mixinClass(final String mixin) {
        try {
            return MixinService.getService().getBytecodeProvider().getClassNode(mixin, false);
        } catch (ClassNotFoundException | IOException | RuntimeException e) {
            return null;
        }
    }

    /** True when {@code injector} is a boundary injector whose every {@code @At} is HEAD, RETURN or TAIL. */
    private static boolean boundary(final AnnotationNode injector) {
        if (!BOUNDARY_INJECTORS.contains(injector.desc)) {
            return false;
        }

        List<Object> values = injector.values == null ? List.of() : injector.values;
        for (int i = 0; i + 1 < values.size(); i += 2) {
            if (!"at".equals(values.get(i))) {
                continue;
            }

            Object at = values.get(i + 1);
            for (Object point : at instanceof List<?> list ? list : List.of(at)) {
                if (!(point instanceof AnnotationNode node) || !BOUNDARY_POINTS.contains(atValue(node))) {
                    return false;
                }
            }
        }

        return true;
    }

    /** The {@code value} of an {@code @At}, or null. */
    private static String atValue(final AnnotationNode at) {
        List<Object> values = at.values == null ? List.of() : at.values;
        for (int i = 0; i + 1 < values.size(); i += 2) {
            if ("value".equals(values.get(i)) && values.get(i + 1) instanceof String value) {
                return value;
            }
        }

        return null;
    }

    /**
     * Whether the method selector {@code text} may name the method {@code name}: it contains it,
     * or it is not a plain name, optionally after an owner and before a descriptor
     * ({@code name}, {@code <init>}, {@code Lowner;name(desc)}); a pattern, a wildcard or a
     * descriptor alone may match any method.
     */
    private static boolean names(final String text, final String name) {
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
}
