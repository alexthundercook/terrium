package dev.terrium.mod.config;

import dev.terrium.mod.TerriumMod;
import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

/**
 * The user's switches, read once from {@code terrium.json5} in the game's config directory: a
 * master switch, {@code enabled}, and one switch per {@link Group}, all on by default. A group
 * that is off applies none of its mixins ({@link TerriumMixinPlugin}), so vanilla's own code runs
 * for that part of generation and the world is the one vanilla generates either way.
 *
 * <p>The file is a JSON5 object whose members are all booleans: bare or quoted keys, {@code //}
 * and block comments, a trailing comma. It is read by {@link Json5Switches} rather than Gson's
 * lenient reader, which refuses a trailing comma and reads a misspelt {@code tru} as a string.
 * An absent file is written with every key on and a comment per key. A malformed file is named
 * in one log line and left as it is, and every switch takes its default; an unknown key is
 * named and ignored.
 *
 * <p>Read when the Mixin configs load, before any game class: nothing here touches
 * {@code net.minecraft}. The effective switches are fixed for the life of the process.
 */
public final class TerriumConfig {
    /** The file's name in the config directory. */
    public static final String FILE_NAME = "terrium.json5";

    /** The master switch's key. */
    static final String ENABLED = "enabled";

    /** One switch each: a part of generation whose mixins apply or not as a whole. */
    public enum Group {
        TERRAIN("terrain", "Terrain shape: density functions, aquifers, carvers, the terrain fill and its heightmaps."),
        NOISE("noise", "Perlin noise sampling."),
        BIOMES("biomes", "Biome lookup from the climate noise."),
        SURFACE("surface", "Surface rules: the blocks of the top layers (grass, sand, ...). Off when region is off."),
        REGION("region", "Biome and chunk lookups in the area a chunk is decorated from. Surface and features need it."),
        FEATURES("features", "Features and ores. Off when region is off."),
        LIGHTING("lighting", "The light engine's propagation and light sources."),
        SAVE("save", "Encoding and compression of saved chunks."),
        SCHEDULING("scheduling", "Ordering and pacing of chunk generation tasks.");

        /** The key in the file. */
        public final String key;
        private final String comment;

        Group(final String key, final String comment) {
            this.key = key;
            this.comment = comment;
        }

        /**
         * The groups this one cannot run without: its code casts the region and its chunks to the
         * interfaces the region group's mixins add.
         */
        Set<Group> requires() {
            return switch (this) {
                case SURFACE, FEATURES -> EnumSet.of(REGION);
                default -> EnumSet.noneOf(Group.class);
            };
        }
    }

    private static final String HEADER = """
        // Terrium's switches. Every switch is on (true) by default. A switch set to false turns
        // that part of Terrium off: vanilla's own code runs for it instead, and the world is the
        // same either way. Use it to work around a conflict with another mod, or to check whether
        // a problem comes from Terrium. Changes take effect at the next start.
        """;

    private static final TerriumConfig CURRENT = load(FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME));

    private final boolean enabled;
    private final Set<Group> on;

    private TerriumConfig(final boolean enabled, final Set<Group> on) {
        this.enabled = enabled;
        this.on = on;
    }

    /** True unless the master switch is off. */
    public static boolean enabled() {
        return CURRENT.enabled;
    }

    /** True when {@code group}'s mixins apply: the master switch, its own and those of the groups it requires are on. */
    public static boolean on(final Group group) {
        return CURRENT.on.contains(group);
    }

    /** The default file: the header, then every key on a line of its own, on, under its comment. */
    static String template() {
        StringBuilder text = new StringBuilder(HEADER).append("{\n");
        text.append("  // Master switch: false applies none of Terrium's changes.\n");
        text.append("  ").append(ENABLED).append(": true,\n");
        for (Group group : Group.values()) {
            text.append("  // ").append(group.comment).append('\n');
            text.append("  ").append(group.key).append(": true,\n");
        }
        return text.append("}\n").toString();
    }

    private static TerriumConfig load(final Path file) {
        Map<String, Boolean> members = read(file);
        boolean enabled = switchOf(members, ENABLED);
        Map<Group, Boolean> switches = new EnumMap<>(Group.class);
        for (Group group : Group.values()) {
            switches.put(group, switchOf(members, group.key));
        }
        for (String key : members.keySet()) {
            if (!ENABLED.equals(key) && keyed(key) == null) {
                TerriumMod.LOG.warn("terrium: {}: unknown key '{}', ignored", file, key);
            }
        }
        return resolve(enabled, switches);
    }

    /** The members of {@code file}, or none (every default) when it is absent, unreadable or malformed. */
    private static Map<String, Boolean> read(final Path file) {
        String text;
        try {
            text = Files.readString(file);
        } catch (NoSuchFileException e) {
            write(file);
            return Map.of();
        } catch (CharacterCodingException e) {
            TerriumMod.LOG.warn("terrium: {} is not UTF-8 text; every switch is on, the file is left as it is", file);
            return Map.of();
        } catch (IOException e) {
            TerriumMod.LOG.warn("terrium: {} cannot be read ({}); every switch is on", file, e.toString());
            return Map.of();
        }
        try {
            return new Json5Switches(text).read();
        } catch (Json5Switches.MalformedException e) {
            TerriumMod.LOG.warn("terrium: {} is malformed ({}); every switch is on, the file is left as it is", file, e.getMessage());
            return Map.of();
        }
    }

    private static void write(final Path file) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, template(), StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            TerriumMod.LOG.warn("terrium: {} cannot be written ({}); every switch is on", file, e.toString());
        }
    }

    private static boolean switchOf(final Map<String, Boolean> members, final String key) {
        return members.getOrDefault(key, Boolean.TRUE);
    }

    private static @Nullable Group keyed(final String key) {
        for (Group group : Group.values()) {
            if (group.key.equals(key)) {
                return group;
            }
        }
        return null;
    }

    /**
     * The effective switches: each group is on when the master switch and its own are on and every
     * group it requires is on, transitively. A group switched off only by a requirement is logged,
     * then one line names every group that is off.
     */
    static TerriumConfig resolve(final boolean enabled, final Map<Group, Boolean> switches) {
        if (!enabled) {
            TerriumMod.LOG.info("terrium: switched off by '{}: false' in {}: no Terrium mixin applies", ENABLED, FILE_NAME);
            return new TerriumConfig(false, EnumSet.noneOf(Group.class));
        }
        Set<Group> on = EnumSet.noneOf(Group.class);
        for (Group group : Group.values()) {
            if (switches.get(group)) {
                on.add(group);
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Group group : Group.values()) {
                if (on.contains(group) && !on.containsAll(group.requires())) {
                    on.remove(group);
                    changed = true;
                    TerriumMod.LOG.info("terrium: {} is off because it requires {}, which is off", group.key, keys(missing(group, on)));
                }
            }
        }
        Set<Group> off = EnumSet.allOf(Group.class);
        off.removeAll(on);
        if (!off.isEmpty()) {
            TerriumMod.LOG.info("terrium: switched off in {}: {}", FILE_NAME, keys(off));
        }
        return new TerriumConfig(true, on);
    }

    private static Set<Group> missing(final Group group, final Set<Group> on) {
        Set<Group> missing = EnumSet.copyOf(group.requires());
        missing.removeAll(on);
        return missing;
    }

    private static String keys(final Set<Group> groups) {
        List<String> keys = new ArrayList<>();
        for (Group group : groups) {
            keys.add(group.key);
        }
        return String.join(", ", keys);
    }
}
