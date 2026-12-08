package org.lolicode.mcbtrfs.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.tree.RootCommandNode;
import net.minecraft.commands.SuggestionBox;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.server.permissions.PermissionSetSupplier;
import org.lolicode.mcbtrfs.command.SnapshotCommandNodeInspector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Wraps the {@link ClientboundCommandsPacket.NodeInspector} in {@link SuggestionBox#toPacket} so
 * safe {@code /snap} and {@code /snapshot} interactive button paths do not carry
 * {@code FLAG_RESTRICTED}, avoiding unnecessary client-side command confirmation popups on
 * Minecraft 1.21.6+ while keeping sensitive subcommands restricted.
 */
@Mixin(SuggestionBox.class)
public abstract class SuggestionBoxMixin {
	@WrapOperation(
		method = "toPacket",
		at = @At(
			value = "NEW",
			target = "(Lcom/mojang/brigadier/tree/RootCommandNode;Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket$NodeInspector;)Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;"
		)
	)
	private ClientboundCommandsPacket btrfsSnapshot$wrapCommandsPacket(
		RootCommandNode<SuggestionContext> root,
		ClientboundCommandsPacket.NodeInspector<PermissionSetSupplier> inspector,
		Operation<ClientboundCommandsPacket> original
	) {
		return original.call(root, SnapshotCommandNodeInspector.wrap(root, inspector));
	}
}
