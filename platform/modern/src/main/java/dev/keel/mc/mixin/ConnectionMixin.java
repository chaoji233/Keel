package dev.keel.mc.mixin;

import dev.keel.mc.KeelMod;
import dev.keel.netty.FallbackConnector;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.net.InetAddress;

/** Reuse the fully configured vanilla bootstrap for TCP fallback and its initializer for QUIC. */
@Mixin(Connection.class)
abstract class ConnectionMixin {
    //? if <1.20.1 {
    /*@Redirect(method = "connectToServer", at = @At(value = "INVOKE",
    *///?} else {
    @Redirect(method = "connect", at = @At(value = "INVOKE",
    //?}
            target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;",
            remap = false))
    private static ChannelFuture keel$connect(Bootstrap tcp, InetAddress address, int port) {
        var config = KeelMod.clientConfig();
        //? if neofml && =1.21.1 {
        /*if (config.clientQuicEnabled() && dev.keel.mc.neoforge.SableCompat.reservesPort(config.quicPort(), port)) {
            return FallbackConnector.connectTcp(tcp, address, port, config);
        }
        *///?}
        return FallbackConnector.connectGame(tcp, address, port, config);
    }
}
