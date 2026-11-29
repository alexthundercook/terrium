package dev.terrium.mod;

import dev.terrium.mod.config.TerriumConfig;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Terrium's entry point.
 *
 * <p>Terrium makes world generation faster while producing exactly vanilla output. Its work
 * is done by the mixins listed in {@code terrium.mixins.json} and the classes they call, as
 * far as the switches of {@link TerriumConfig} let them apply; this initializer only reports
 * that the mod loaded, with the version the loader read from {@code fabric.mod.json}, and
 * whether its master switch turned it off.
 */
public final class TerriumMod implements ModInitializer {
    public static final String MOD_ID = "terrium";
    public static final Logger LOG = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        String version = FabricLoader.getInstance()
                .getModContainer(MOD_ID)
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
        if (TerriumConfig.enabled()) {
            LOG.info("[{}] Terrium {} loaded", MOD_ID, version);
        } else {
            LOG.info("[{}] Terrium {} loaded, switched off in {}", MOD_ID, version, TerriumConfig.FILE_NAME);
        }
    }
}
