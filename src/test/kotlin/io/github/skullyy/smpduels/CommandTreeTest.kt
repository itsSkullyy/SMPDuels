package io.github.skullyy.smpduels

import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.RootCommandNode
import io.netty.buffer.Unpooled
import net.minecraft.server.Bootstrap
import net.minecraft.SharedConstants
import net.minecraft.server.permissions.PermissionSet
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.protocol.game.ClientboundCommandsPacket
import net.minecraft.data.registries.VanillaRegistries
import net.minecraft.commands.Commands
import net.minecraft.commands.CommandSourceStack
import net.minecraft.resources.Identifier
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/** Sends the command tree through the same encode/decode path a joining client uses. */
class CommandTreeTest {
    companion object {
        @JvmStatic @BeforeAll
        fun boot() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
            Duels.config = DuelConfig()
        }
    }

    private val inspector = object : ClientboundCommandsPacket.NodeInspector<CommandSourceStack> {
        override fun suggestionId(node: ArgumentCommandNode<CommandSourceStack, *>): Identifier? = null
        override fun isExecutable(node: CommandNode<CommandSourceStack>) = node.command != null
        override fun isRestricted(node: CommandNode<CommandSourceStack>) = false
    }

    // Same as Commands.fillUsableCommands
    private fun copy(from: CommandNode<CommandSourceStack>, to: CommandNode<CommandSourceStack>, source: CommandSourceStack,
                     nodes: MutableMap<CommandNode<CommandSourceStack>, CommandNode<CommandSourceStack>>) {
        for (child in from.children) {
            if (!child.canUse(source)) continue
            val builder = child.createBuilder()
            if (builder.redirect != null) builder.redirect(nodes[builder.redirect])
            val built = builder.build()
            nodes[child] = built
            to.addChild(built)
            if (child.children.isNotEmpty()) copy(child, built, source, nodes)
        }
    }

    private fun roundTrip(source: CommandSourceStack) {
        val access = Commands.createValidationContext(VanillaRegistries.createLookup())
        val manager = Commands(Commands.CommandSelection.DEDICATED, access)
        DuelCommand.register(manager.dispatcher)
        val root = RootCommandNode<CommandSourceStack>()
        copy(manager.dispatcher.root, root, source, hashMapOf(manager.dispatcher.root to root))
        val buf = FriendlyByteBuf(Unpooled.buffer())
        ClientboundCommandsPacket.STREAM_CODEC.encode(buf, ClientboundCommandsPacket(root, inspector))
        ClientboundCommandsPacket.STREAM_CODEC.decode(buf)
    }

    @Test fun player() = roundTrip(Commands.createCompilationContext(PermissionSet.NO_PERMISSIONS))

    @Test fun operator() = roundTrip(Commands.createCompilationContext(PermissionSet.ALL_PERMISSIONS))
}
