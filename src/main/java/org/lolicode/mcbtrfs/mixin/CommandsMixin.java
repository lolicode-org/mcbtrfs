package org.lolicode.mcbtrfs.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.brigadier.tree.RootCommandNode;
import org.lolicode.mcbtrfs.command.SnapshotCommandNodeInspector;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Wraps the {@link ClientboundCommandsPacket.NodeInspector} in {@link Commands#sendCommands} so
 * safe {@code /snap} and {@code /snapshot} interactive button paths do not carry
 * {@code FLAG_RESTRICTED}, avoiding unnecessary client-side command confirmation popups on
 * Minecraft 1.21.6+ while keeping sensitive subcommands restricted.
 */
@Mixin(Commands.class)
public abstract class CommandsMixin {
	@WrapOperation(
		method = "sendCommands",
		at = @At(
			value = "NEW",
			target = "(Lcom/mojang/brigadier/tree/RootCommandNode;Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket$NodeInspector;)Lnet/minecraft/network/protocol/game/ClientboundCommandsPacket;"
		)
	)
	private ClientboundCommandsPacket btrfsSnapshot$wrapCommandsPacket(
		RootCommandNode<CommandSourceStack> root,
		ClientboundCommandsPacket.NodeInspector<CommandSourceStack> inspector,
		Operation<ClientboundCommandsPacket> original
	) {
		return original.call(root, SnapshotCommandNodeInspector.wrap(root, inspector));
	}
}
