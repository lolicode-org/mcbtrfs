package org.lolicode.mcbtrfs.mixin;

import org.lolicode.mcbtrfs.core.RestoreShutdownController;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Runs at priority 2000 at the tail of `DedicatedServer.onServerExit()` (after `stopServer()` and
 * `ServerLifecycleEvents.SERVER_STOPPED` have completed) to trigger a clean non-zero exit code for
 * `systemd` restore-restarts when configured and no crash occurred.
 */
@Mixin(value = DedicatedServer.class, priority = 2000)
public abstract class DedicatedServerMixin {
	@Inject(method = "onServerExit", at = @At("TAIL"))
	private void btrfsSnapshot$onDedicatedServerExitTail(CallbackInfo ci) {
		RestoreShutdownController.onDedicatedServerExitTail();
	}
}
