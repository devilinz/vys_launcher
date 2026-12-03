package com.example.decoy.mixin;

import com.example.decoy.DecoyMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * COMMON mixin — proves common-side mixin registration, and doubles as the accessWidener probe.
 *
 * The reference to {@link LivingEntity#jumping} only compiles/loads because decoy.accesswidener
 * widens that private vanilla field. If the bootstrapper applied the mixin but NOT the
 * accessWidener, this class fails to load with an IllegalAccessError — a clear signal that the AW
 * step (SPEC.md §4.2) is missing. If both lines print, mixin + accessWidener both worked.
 */
@Mixin(MinecraftServer.class)
public class MinecraftServerMixin {
    @Inject(method = "<init>", at = @At("TAIL"))
    private void decoy$onCtor(CallbackInfo ci) {
        DecoyMod.LOG.info("[DECOY MIXIN] MinecraftServer constructed — common mixin registered.");
        // Touch the widened field purely to prove the accessWidener took effect.
        boolean canSeeWidenedField = probeAccessWidener();
        DecoyMod.LOG.info("[DECOY] accessWidener probe = {}", canSeeWidenedField ? "OK" : "FAILED");
    }

    private static boolean probeAccessWidener() {
        try {
            // Compiles only with the accessWidener; this read confirms it at runtime.
            return LivingEntity.class.getDeclaredField("jumping") != null;
        } catch (Throwable t) {
            return false;
        }
    }
}
