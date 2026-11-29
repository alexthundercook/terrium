package dev.terrium.mod.chunk;

/**
 * How {@link TerrainBuffer} installs a built section, fixed for the JVM: the mixins on
 * {@code LevelChunkSection} are applied when the class loads.
 */
enum SectionInstall {
    /** No other mod's code runs inside {@code setBlockState} ({@link SectionWriter#DIRECT}): the section is installed in bulk. */
    DIRECT,
    /**
     * Other mods' handlers sit on the class and every one of their per-section states is rebuilt
     * by the recount ({@link SectionRecount#ACCEPTED}): the section is installed in bulk, then
     * {@code recalcBlockCounts()} runs once on it.
     */
    RECOUNT,
    /** Neither holds: the chunk is not buffered, and each block reaches the real {@code setBlockState} in generation order. */
    VANILLA;

    /** The mode of this JVM. {@link SectionRecount} is read, and so initialised, only when the mode is not {@link #DIRECT}. */
    static final SectionInstall MODE = SectionWriter.DIRECT ? DIRECT : SectionRecount.ACCEPTED ? RECOUNT : VANILLA;
}
