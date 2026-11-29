package dev.terrium.mod.climate;

/** Implemented by {@code Climate.ParameterList} (mixin): its lazily built {@link ClimateLookup}. */
public interface ClimateLookupHolder {
    ClimateLookup terrium$climateLookup();
}
