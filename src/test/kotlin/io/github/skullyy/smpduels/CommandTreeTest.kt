package io.github.skullyy.smpduels

import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.RootCommandNode
import io.netty.buffer.Unpooled
import net.minecraft.Bootstrap
import net.minecraft.SharedConstants
import net.minecraft.command.permission.PermissionPredicate
import net.minecraft.network.PacketByteBuf
import net.minecraft.network.packet.s2c.play.CommandTreeS2CPacket
import net.minecraft.registry.BuiltinRegistries
import net.minecraft.server.command.CommandManager
import net.minecraft.server.command.ServerCommandSource
import net.minecraft.util.Identifier
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/** Sends the command tree through the same encode/decode path a joining client uses. */
class CommandTreeTest {
    companion object {
        @JvmStatic @BeforeAll
        fun boot() {
            SharedConstants.createGameVersion()
            Bootstrap.initialize()
            Duels.config = DuelConfig()
        }
    }

    private val inspector = object : CommandTreeS2CPacket.CommandNodeInspector<ServerCommandSource> {
        override fun getSuggestionProviderId(node: ArgumentCommandNode<ServerCommandSource, *>): Identifier? = null
        override fun isExecutable(node: CommandNode<ServerCommandSource>) = node.command != null
        override fun hasRequiredLevel(node: CommandNode<ServerCommandSource>) = false
    }

    // Same as CommandManager.deepCopyNodes
    private fun copy(from: CommandNode<ServerCommandSource>, to: CommandNode<ServerCommandSource>, source: ServerCommandSource,
                     nodes: MutableMap<CommandNode<ServerCommandSource>, CommandNode<ServerCommandSource>>) {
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

    private fun roundTrip(source: ServerCommandSource) {
        val access = CommandManager.createRegistryAccess(BuiltinRegistries.createWrapperLookup())
        val manager = CommandManager(CommandManager.RegistrationEnvironment.DEDICATED, access)
        DuelCommand.register(manager.dispatcher)
        val root = RootCommandNode<ServerCommandSource>()
        copy(manager.dispatcher.root, root, source, hashMapOf(manager.dispatcher.root to root))
        val buf = PacketByteBuf(Unpooled.buffer())
        CommandTreeS2CPacket.CODEC.encode(buf, CommandTreeS2CPacket(root, inspector))
        CommandTreeS2CPacket.CODEC.decode(buf)
    }

    @Test fun player() = roundTrip(CommandManager.createSource(PermissionPredicate.NONE))

    @Test fun operator() = roundTrip(CommandManager.createSource(PermissionPredicate.ALL))
}
