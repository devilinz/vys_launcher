package com.example.decoy;

import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Common entrypoint. Prints a clearly-identifiable line so the bootstrapper test can confirm the
 * mod's code was loaded from RAM and its {@code main} entrypoint was invoked. See SPEC.md §7.
 */
public class DecoyMod implements ModInitializer {
    public static final Logger LOG = LoggerFactory.getLogger("decoy");

    @Override
    public void onInitialize() {
        LOG.info("[DECOY] main entrypoint ran — mod code loaded (from RAM if the bootstrapper worked).");
    }
}
