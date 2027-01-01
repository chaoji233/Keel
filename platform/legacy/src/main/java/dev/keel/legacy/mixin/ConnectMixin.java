package dev.keel.legacy.mixin;

import dev.keel.legacy.LegacyNetwork;
import dev.keel.legacy.LoginInitializer;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.net.InetAddress;

//? if fabric {
/*@Mixin(targets = "net.minecraft.class_2535", remap = false)
*///?} else {
@Mixin(targets = "net.minecraft.network.NetworkManager", remap = false)
//?}
abstract class ConnectMixin {
    @Redirect(method = {"func_181124_a", "method_10753"}, at = @At(value = "INVOKE",
            target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"))
    private static ChannelFuture keel$connect(Bootstrap tcp, InetAddress host, int port) {
        if (LegacyNetwork.clientSettings() != null && LegacyNetwork.clientSettings().clientTcpEnabled()) {
            tcp.handler(new LoginInitializer(tcp.config().handler()));
        }
        return LegacyNetwork.connect(tcp, host, port);
    }
}
