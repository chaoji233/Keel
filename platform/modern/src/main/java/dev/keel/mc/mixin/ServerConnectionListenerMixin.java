package dev.keel.mc.mixin;

import dev.keel.core.chunk.TerrainPool;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.QuicServer;
import dev.keel.core.server.QuicListeners;
import dev.keel.mc.KeelMod;
import dev.keel.mc.chunk.TerrainSource;
import dev.keel.netty.QuicChannel;
import dev.keel.netty.ServerMetrics;
import dev.keel.netty.TcpGameChannel;
import dev.keel.netty.chunk.TerrainHistory;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerConnectionListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Opens a QUIC endpoint on the same port as every TCP listener. This covers dedicated
 * servers and "Open to LAN", which both go through {@code startTcpServerListener}.
 */
@Mixin(ServerConnectionListener.class)
abstract class ServerConnectionListenerMixin implements TerrainSource {
    @Shadow public abstract MinecraftServer getServer();

    //? if <1.18 {
    /*@Shadow @org.spongepowered.asm.mixin.Final private List<net.minecraft.network.Connection> connections;

    @Override public List<net.minecraft.network.Connection> keel$connections() {
        return connections;
    }
    *///?}

    @Unique private final ServerMetrics keel$metrics = new ServerMetrics();

    @Override public ServerMetrics keel$metrics() { return keel$metrics; }

    @Unique private final TerrainPool keel$terrainPool = new TerrainPool();

    @Override
    public TerrainPool keel$terrainPool() {
        return keel$terrainPool;
    }

    @Unique
    private final List<QuicServer> keel$quicServers = new ArrayList<>();
    @Unique private volatile int keel$voicePort;

    @Override
    public boolean keel$retainVoicePort(int requested, int current) {
        synchronized (keel$quicServers) {
            // A configured port alone is insufficient: the bind may have failed.
            if (current <= 0 || current == requested
                    || keel$quicServers.stream().noneMatch(endpoint -> endpoint.port() == requested)) {
                return false;
            }
            keel$voicePort = current;
            return true;
        }
    }

    @Override public int keel$voicePort() { return keel$voicePort; }

    @Override
    public String keel$udpPorts() {
        synchronized (keel$quicServers) {
            return keel$quicServers.stream().map(QuicServer::port).toList().toString();
        }
    }

    @Redirect(method = "startTcpServerListener", at = @At(value = "INVOKE",
            target = "Lio/netty/bootstrap/ServerBootstrap;bind()Lio/netty/channel/ChannelFuture;", remap = false))
    private ChannelFuture keel$bindQuic(ServerBootstrap tcp) {
        keel$metrics.attach(tcp);
        var config = KeelMod.store() == null ? KeelMod.config() : KeelMod.store().startup();
        var gameInitializer = tcp.config().childHandler();
        var routes = TcpGameChannel.listen(tcp, config);
        ChannelFuture bound = tcp.bind().syncUninterruptibly();
        if (routes != null) bound.channel().closeFuture().addListener(done -> routes.close());
        InetSocketAddress local = (InetSocketAddress) bound.channel().localAddress();
        if (config.deltaHistoryEnabled()) new TerrainHistory().attach(bound.channel());
        //? if neofml && =1.21.1 {
        /*if (config.quicEnabled() && dev.keel.mc.neoforge.SableCompat.reservesPort(config.quicPort(), local.getPort())) {
            KeelLog.info("Sable uses UDP " + local.getPort() + ". Skipping QUIC and keeping TCP available.");
            return bound;
        }
        *///?}
        int port = config.quicPort() == 0 ? local.getPort() : config.quicPort();
        QuicServer server = QuicListeners.open(config, local.getAddress(), local.getPort(),
                QuicChannel.acceptor(tcp.config().childGroup(), new InetSocketAddress(local.getAddress(), port),
                        gameInitializer, KeelMod::config, keel$metrics, routes));
        if (server != null) {
            synchronized (keel$quicServers) {
                keel$quicServers.add(server);
            }
            keel$notifyHost(server.port());
        }
        return bound;
    }

    @Unique
    private void keel$notifyHost(int port) {
        var server = getServer();
        if (server.isDedicatedServer()) {
            KeelLog.info("zh".equals(Locale.getDefault().getLanguage())
                    ? "已加载 Keel 模组。为获得最佳联机体验，建议在放行 TCP 的同时放行 UDP 端口 " + port
                            + "（QUIC）。此项可选，不放行也能通过 TCP 联机。"
                    : "Keel loaded. For best performance, allow UDP port " + port
                            + " (QUIC) alongside TCP. This is optional; players can still connect over TCP.");
            return;
        }
        // Open to LAN can run on the client thread. Only the local host needs this hint.
        server.execute(() -> {
            for (var player : server.getPlayerList().getPlayers()) {
                if (((ServerListenerAccessor) player.connection).keel$connection().isMemoryConnection()) {
                    //? if <1.19 {
                    /*player.sendMessage(new net.minecraft.network.chat.TranslatableComponent("keel.server.udp_hint",
                            Integer.toString(port)), net.minecraft.Util.NIL_UUID);
                    *///?} else {
                    player.sendSystemMessage(Component.translatable("keel.server.udp_hint", Integer.toString(port)));
                    //?}
                    break;
                }
            }
        });
    }

    //? if >=26.2 {
    /*@Inject(method = {"stop", "stopTcpServerListener"}, at = @At("TAIL"))
    *///?} else {
    @Inject(method = "stop", at = @At("TAIL"))
    //?}
    private void keel$closeQuic(CallbackInfo ci) {
        synchronized (keel$quicServers) {
            keel$quicServers.forEach(QuicServer::close);
            keel$quicServers.clear();
            keel$voicePort = 0;
        }
    }
}
