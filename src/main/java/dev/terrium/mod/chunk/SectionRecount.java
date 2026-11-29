package dev.terrium.mod.chunk;

import dev.terrium.mod.TerriumMod;
import dev.terrium.mod.compat.LoadConflicts;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import org.spongepowered.asm.service.MixinService;

/**
 * Whether every other mod's per-section state on {@link LevelChunkSection} is rebuilt by
 * {@code recalcBlockCounts}, so that a section installed in bulk and then recounted once ends
 * with the state those mods' {@code setBlockState} handlers would have left. Read only when
 * {@link SectionWriter#DIRECT} is false (the class carries such handlers); fixed for the JVM,
 * since mixins are applied when the class loads.
 *
 * <p>{@link TerrainBuffer} installs each section of a fresh {@code ProtoChunk} (every section
 * the all-AIR container of {@code LevelChunkSection(PalettedContainerFactory)}, never read by
 * anyone before the install, before INITIALIZE_LIGHT) and then calls the real
 * {@code recalcBlockCounts()} once. Per-section state against what the per-block writes leave:
 * <ul>
 *   <li>vanilla's four counters: {@code setBlockState} adds and removes, per block, exactly the
 *       terms {@code recalcBlockCounts}'s counter sums per state (not air; then randomly ticking;
 *       non-empty fluid; then its fluid randomly ticking), with the same {@code isAir} on both
 *       sides when Fabric API redirects it in each;</li>
 *   <li>a mod's counts per block flag: seeded with 4096 for AIR's flags at construction, then
 *       moved by each write from the old state's flags to the new one's, they end as the number
 *       of blocks with each flag; a recount resets them at its head and adds every state's count
 *       (AIR's included) to its flags: the same numbers;</li>
 *   <li>a mod's randomly ticking blocks per group of positions: zero at construction for AIR,
 *       one more or less per write at the written position; a recount clears them and counts
 *       each group from the contents (or scans every position): the same bytes;</li>
 *   <li>a mod's block change listener: one that can only be attached to sections of chunks at
 *       FULL status is never on such a section, so the writes would notify no one.</li>
 * </ul>
 *
 * <p>The rule, read from what Mixin leaves observable: every method merged into the class
 * carries {@link MixinMerged} naming its mixin, whose own class is then read. A mixin
 * <em>hooks the recount</em> when its class declares an injector, with a
 * {@code PalettedContainer.CountConsumer} parameter (it sees or replaces the counter), whose
 * every method selector names {@code recalcBlockCounts} alone, and such a handler is merged
 * into the class. The verdict is true when every merged method taking a callback type
 * ({@link SectionWriter#CALLBACK_TYPES}: code run at a point of a method) comes from a mixin
 * that hooks the recount, and every instance field vanilla does not declare is declared by a
 * merged mixin that hooks the recount or declares no injector and no overwrite at all (it only
 * holds state for the others). A mixin whose class cannot be read, a field no merged mixin
 * declares, a selector that names more than the recount, and a recount replaced by an overwrite
 * all make the verdict false: each keeps the per-block writes, which run every handler as
 * without this mod. Value modifiers without a callback type and without a field (a redirect of
 * {@code isAir}) are accepted, as {@link SectionWriter#DIRECT} accepts them.
 */
final class SectionRecount {
    private static final String COUNT_CONSUMER = Type.getDescriptor(PalettedContainer.CountConsumer.class);
    private static final Set<String> RECOUNT_SELECTORS = Set.of(
        "recalcBlockCounts", "recalcBlockCounts()V", "Lnet/minecraft/world/level/chunk/LevelChunkSection;recalcBlockCounts()V");
    private static final List<String> HANDLER_PACKAGES = List.of(
        "Lorg/spongepowered/asm/mixin/injection/", "Lcom/llamalad7/mixinextras/injector/", "Lorg/spongepowered/asm/mixin/Overwrite;");

    /** Declared after the constants {@link #decide} reads, which a static initialiser sets in order. */
    static final boolean ACCEPTED = decide();

    private SectionRecount() {
    }

    /** What a foreign mixin's own class shows. */
    private record Role(boolean hooksRecount, boolean passive, ClassNode node) {
    }

    private static boolean decide() {
        try {
            Map<String, Role> roles = new LinkedHashMap<>();
            String refusal = refusal(roles);
            if (refusal == null) {
                TerriumMod.LOG.info("LevelChunkSection's foreign state is rebuilt by recalcBlockCounts (mixins {}): terrain sections are installed in bulk and recounted",
                    String.join(", ", roles.keySet()));
                return true;
            }

            TerriumMod.LOG.info("LevelChunkSection {}: terrain block writes go through setBlockState", refusal);
            return false;
        } catch (RuntimeException | LinkageError e) {
            TerriumMod.LOG.info("LevelChunkSection's mixins cannot be inspected ({}): terrain block writes go through setBlockState", e.toString());
            return false;
        }
    }

    /** Why the verdict is false, or null when it holds; fills {@code roles} with the foreign mixins read. */
    private static String refusal(final Map<String, Role> roles) {
        Set<String> mergedCounter = new HashSet<>();
        for (Method method : LevelChunkSection.class.getDeclaredMethods()) {
            MixinMerged merged = method.getAnnotation(MixinMerged.class);
            if (merged == null || LoadConflicts.ours(merged.mixin())) {
                continue;
            }

            if (!roles.containsKey(merged.mixin())) {
                Role role = role(merged.mixin());
                if (role == null) {
                    return "has mixin " + merged.mixin() + " whose class cannot be read";
                }

                roles.put(merged.mixin(), role);
            }

            if (takesCounter(method)) {
                mergedCounter.add(merged.mixin());
            }
        }

        for (Method method : LevelChunkSection.class.getDeclaredMethods()) {
            if (takesCallback(method)) {
                MixinMerged merged = method.getAnnotation(MixinMerged.class);
                if (merged == null || !hooksRecount(roles, mergedCounter, merged.mixin())) {
                    return "has handler " + method.getName() + (merged == null ? "" : " of " + merged.mixin()) + " whose mixin does not rebuild its state in recalcBlockCounts";
                }
            }
        }

        for (Field field : LevelChunkSection.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || SectionWriter.VANILLA_FIELDS.contains(field.getName())) {
                continue;
            }

            String owner = owner(roles, field);
            if (owner == null) {
                return "has field " + field.getName() + " that no merged mixin declares";
            }

            if (!roles.get(owner).passive() && !hooksRecount(roles, mergedCounter, owner)) {
                return "has field " + field.getName() + " of " + owner + ", whose handlers do not rebuild it in recalcBlockCounts";
            }
        }

        return null;
    }

    private static boolean hooksRecount(final Map<String, Role> roles, final Set<String> mergedCounter, final String mixin) {
        Role role = roles.get(mixin);
        return role != null && role.hooksRecount() && mergedCounter.contains(mixin);
    }

    private static boolean takesCallback(final Method method) {
        for (Class<?> type : method.getParameterTypes()) {
            if (SectionWriter.CALLBACK_TYPES.contains(type.getName())) {
                return true;
            }
        }

        return false;
    }

    private static boolean takesCounter(final Method method) {
        for (Class<?> type : method.getParameterTypes()) {
            if (type == PalettedContainer.CountConsumer.class) {
                return true;
            }
        }

        return false;
    }

    /** The merged mixin whose class declares {@code field} (not as a shadow), or null. */
    private static String owner(final Map<String, Role> roles, final Field field) {
        String desc = Type.getDescriptor(field.getType());
        for (Map.Entry<String, Role> entry : roles.entrySet()) {
            for (FieldNode node : entry.getValue().node().fields) {
                if (node.name.equals(field.getName()) && node.desc.equals(desc) && !annotated(node.visibleAnnotations, node.invisibleAnnotations, "Lorg/spongepowered/asm/mixin/Shadow;")) {
                    return entry.getKey();
                }
            }
        }

        return null;
    }

    private static Role role(final String mixin) {
        ClassNode node;
        try {
            node = MixinService.getService().getBytecodeProvider().getClassNode(mixin, false);
        } catch (ClassNotFoundException | IOException e) {
            return null;
        }

        boolean hooksRecount = false;
        boolean passive = true;
        for (MethodNode method : node.methods) {
            boolean handler = false;
            for (List<AnnotationNode> annotations : List.of(nonNull(method.visibleAnnotations), nonNull(method.invisibleAnnotations))) {
                for (AnnotationNode annotation : annotations) {
                    if (isHandler(annotation.desc)) {
                        handler = true;
                        if (method.desc.contains(COUNT_CONSUMER) && selectsRecountOnly(annotation)) {
                            hooksRecount = true;
                        }
                    }
                }
            }

            passive &= !handler;
        }

        return new Role(hooksRecount, passive, node);
    }

    private static boolean isHandler(final String desc) {
        for (String prefix : HANDLER_PACKAGES) {
            if (desc.startsWith(prefix)) {
                return true;
            }
        }

        return false;
    }

    /** True when the annotation has method selectors and each names {@code recalcBlockCounts} exactly. */
    private static boolean selectsRecountOnly(final AnnotationNode annotation) {
        List<Object> values = annotation.values;
        if (values == null) {
            return false;
        }

        boolean any = false;
        for (int i = 0; i + 1 < values.size(); i += 2) {
            Object key = values.get(i);
            Object value = values.get(i + 1);
            if ("target".equals(key)) {
                return false;
            }

            if ("method".equals(key)) {
                for (Object selector : value instanceof List<?> list ? list : List.of(value)) {
                    if (!(selector instanceof String text) || !RECOUNT_SELECTORS.contains(text.strip())) {
                        return false;
                    }

                    any = true;
                }
            }
        }

        return any;
    }

    private static boolean annotated(final List<AnnotationNode> visible, final List<AnnotationNode> invisible, final String desc) {
        for (List<AnnotationNode> annotations : List.of(nonNull(visible), nonNull(invisible))) {
            for (AnnotationNode annotation : annotations) {
                if (annotation.desc.equals(desc)) {
                    return true;
                }
            }
        }

        return false;
    }

    private static List<AnnotationNode> nonNull(final List<AnnotationNode> annotations) {
        return annotations == null ? List.of() : annotations;
    }
}
