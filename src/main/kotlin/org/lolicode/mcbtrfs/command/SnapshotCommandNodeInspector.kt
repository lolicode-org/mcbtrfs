package org.lolicode.mcbtrfs.command

import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.LiteralCommandNode
import com.mojang.brigadier.tree.RootCommandNode
import net.minecraft.network.protocol.game.ClientboundCommandsPacket
import net.minecraft.resources.Identifier
import java.util.IdentityHashMap

/**
 * Wraps Vanilla's [ClientboundCommandsPacket.NodeInspector] when serializing a player's already
 * permission-filtered command tree in `Commands.sendCommands`.
 *
 * Minecraft 1.21.6+ marks command nodes with `FLAG_RESTRICTED` by testing each node's Brigadier
 * requirement predicate against a dummy `NO_PERMISSIONS` compilation source. On the client, any
 * `ClickEvent.RunCommand` traversing a restricted node triggers a confirmation popup — even for
 * benign/read-only chat buttons or custom commands granted to all players via permission mods.
 *
 * This inspector selectively clears `FLAG_RESTRICTED` on `/snap` and `/snapshot` interactive button
 * paths while preserving restriction on sensitive/suggest-only subcommands (`create`, `delete`,
 * `prune`, and `restore <id>`). Because `/snap restore <id>` remains restricted and its UI buttons
 * use `SuggestCommand`, only an intentional operator-initiated restore can open the 30-second
 * confirmation window, allowing the follow-up `restore confirm <id>` and `restore cancel` buttons
 * to click smoothly without a secondary client popup.
 *
 * Server-side authorization and `fillUsableCommands` tab-completion filtering remain completely
 * unchanged.
 */
object SnapshotCommandNodeInspector {
	private val ROOT_NAMES: List<String> = listOf("snap", "snapshot")
	private val UNRESTRICTED_SUBTREES: Set<String> = setOf(
		"help",
		"list",
		"search",
		"info",
		"status",
		"pin",
		"unpin",
		"note",
		"dismiss",
		"reload",
	)
	private const val RESTORE_LITERAL: String = "restore"
	private val UNRESTRICTED_RESTORE_SUBTREES: Set<String> = setOf("cancel", "confirm")

	@JvmStatic
	fun <S : Any> wrap(
		root: RootCommandNode<S>,
		delegate: ClientboundCommandsPacket.NodeInspector<S>,
	): ClientboundCommandsPacket.NodeInspector<S> {
		var overrides: IdentityHashMap<CommandNode<S>, Boolean>? = null

		for (rootName in ROOT_NAMES) {
			val cmdRoot = root.getChild(rootName) as? LiteralCommandNode<S> ?: continue
			val map = overrides ?: IdentityHashMap<CommandNode<S>, Boolean>().also { overrides = it }

			// The root literal must be unrestricted so any safe child branch can pass client verification.
			map[cmdRoot] = false

			for (child in cmdRoot.children) {
				if (child !is LiteralCommandNode<S>) continue
				when {
					child.literal in UNRESTRICTED_SUBTREES ->
						markSubtreeUnrestricted(child, map)
					child.literal == RESTORE_LITERAL -> {
						val restoreWasRestricted = delegate.isRestricted(child)
						map[child] = false
						for (restoreChild in child.children) {
							if (restoreChild is LiteralCommandNode<S> && restoreChild.literal in UNRESTRICTED_RESTORE_SUBTREES) {
								markSubtreeUnrestricted(restoreChild, map)
							} else if (restoreWasRestricted) {
								// Push the parent `restore` node's restriction down onto `/snap restore <id>`
								// (which has no separate `.requires` predicate of its own).
								map[restoreChild] = true
							}
						}
					}
					// `create`, `delete`, `prune`, and any unknown children intentionally remain untouched
					// so they delegate straight to `delegate.isRestricted(node)`.
				}
			}
		}

		val resolvedOverrides = overrides ?: return delegate
		return object : ClientboundCommandsPacket.NodeInspector<S> {
			override fun suggestionId(node: ArgumentCommandNode<S, *>): Identifier? =
				delegate.suggestionId(node)

			override fun isExecutable(node: CommandNode<S>): Boolean =
				delegate.isExecutable(node)

			override fun isRestricted(node: CommandNode<S>): Boolean =
				resolvedOverrides[node] ?: delegate.isRestricted(node)
		}
	}

	private fun <S : Any> markSubtreeUnrestricted(
		node: CommandNode<S>,
		overrides: IdentityHashMap<CommandNode<S>, Boolean>,
	) {
		if (overrides.containsKey(node)) return
		overrides[node] = false
		for (child in node.children) {
			markSubtreeUnrestricted(child, overrides)
		}
	}
}
