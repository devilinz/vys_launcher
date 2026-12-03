package com.example.decoy;

import net.fabricmc.api.ClientModInitializer;

/**
 * Client entrypoint. Confirms the client side loaded + was invoked from RAM. See SPEC.md §7.
 */
public class DecoyModClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        DecoyMod.LOG.info("[DECOY] client entrypoint ran.");
    }
}
