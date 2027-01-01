package dev.keel.mc.config;

import dev.keel.core.config.ConfigMessage;
import dev.keel.core.config.ConfigService;
import dev.keel.mc.KeelMod;
import dev.keel.mc.chunk.TerrainSource;
import dev.keel.netty.ConnectionMetrics;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

/** Resolve permissions from the current player list on the server thread. */
public final class ConfigServer {
    private ConfigServer() {}

    public static ConfigService service(MinecraftServer server) {
        return new ConfigService(KeelMod.store(), edits -> {
            var config = KeelMod.config();
            var trace = KeelMod.traceSettings();
            if (server == null) ConnectionMetrics.applySettings(edits, config, trace, null);
            else server.execute(() -> ConnectionMetrics.applySettings(edits, config, trace,
                    ((TerrainSource) server.getConnection()).keel$metrics()));
        });
    }

    private static int access(MinecraftServer server, ServerPlayer player) {
        if (!server.isDedicatedServer()) return 0;
        //? if nameandid {
        /*var entry = server.getPlayerList().getOps().get(player.nameAndId());
        *///?} else {
        var entry = server.getPlayerList().getOps().get(player.getGameProfile());
        //?}
        //? if >=1.21.11 {
        /*return entry == null ? 0 : entry.permissions().level().id();
        *///?} else {
        return entry == null ? 0 : entry.getLevel();
        //?}
    }

    public static int open(CommandSourceStack source) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        var player = source.getPlayerOrException();
        var server = source.getServer();
        var open = service(server).open(access(server, player));
        player.connection.send(new ConfigPayload(open).toClient());
        return 1;
    }

    public static void receive(ServerGamePacketListenerImpl listener, ConfigMessage message) {
        if (message.action != ConfigMessage.Action.EDIT || !message.running.isEmpty()) return;
        //? if >=1.21.6 {
        /*var server = listener.player.level().getServer();
        *///?} else {
        var server = listener.player.server;
        //?}
        server.execute(() -> {
            ServerPlayer player = listener.player;
            if (server.getPlayerList().getPlayer(player.getUUID()) != player || player.connection != listener) return;
            var response = service(server).receive(message, access(server, player));
            listener.send(new ConfigPayload(response).toClient());
        });
    }
}
