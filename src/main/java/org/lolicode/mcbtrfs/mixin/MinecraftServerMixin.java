package org.lolicode.mcbtrfs.mixin;

import org.lolicode.mcbtrfs.core.RestoreShutdownController;
import net.minecraft.CrashReport;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin {
	@Inject(method = "onServerCrash", at = @At("HEAD"))
	private void btrfsSnapshot$onServerCrash(CrashReport report, CallbackInfo ci) {
		RestoreShutdownController.markServerCrashed();
	}
}
