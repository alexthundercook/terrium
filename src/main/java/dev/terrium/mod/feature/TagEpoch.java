package dev.terrium.mod.feature;

/**
 * Counts tag rebinds of registry holders ({@code Holder.Reference.bindTags}: registry freeze,
 * world load and every data pack reload). Caches of tag-dependent verdicts compare it and
 * drop their entries when it moved.
 */
public final class TagEpoch {
    private static volatile int epoch;

    private TagEpoch() {}

    public static int current() {
        return epoch;
    }

    /** Lost updates between racing binders are fine: any change is enough. */
    @SuppressWarnings("NonAtomicOperationOnVolatileField") // reason: bump only needs the value to change; a lost increment between racing binders still changes it
    public static void bump() {
        epoch++;
    }
}
