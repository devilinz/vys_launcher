package com.example.decoy.mixin;

import com.example.decoy.DecoyMod;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * CLIENT mixin — the key pass/fail signal for the bootstrapper (SPEC.md §4.2, §7).
 *
 * TitleScreen is constructed AFTER Fabric's preLaunch phase, so if this line prints, the
 * bootstrapper registered the mixin config early enough for the Mixin transformer to pick it up
 * and weave a vanilla class. If the bootstrapper only added the mod at/after preLaunch, this
 * injection is silently absent — exactly the failure §4.2 warns about.
 */
@Mixin(TitleScreen.class)
public class TitleScreenMixin {
    @Inject(method = "init", at = @At("HEAD"))
    private void decoy$onInit(CallbackInfo ci) {
        DecoyMod.LOG.info("[DECOY MIXIN] TitleScreen init — client mixin registered early enough. THE HARD PART WORKS.");
    }
}
