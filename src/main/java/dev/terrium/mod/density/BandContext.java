package dev.terrium.mod.density;

/** Duck interface mixed into {@code SamplerContext}: its {@link BandState}. */
public interface BandContext {
    BandState terrium$bands(boolean create);
}
