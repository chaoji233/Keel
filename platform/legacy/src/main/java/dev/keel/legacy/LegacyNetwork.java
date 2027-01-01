package dev.keel.legacy;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.config.ConfigStore;
import dev.keel.core.config.ConfigService;
import dev.keel.core.log.KeelLog;
import dev.keel.core.log.LogLevel;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.QuicServer;
import dev.keel.core.server.QuicListeners;
import dev.keel.netty.FallbackConnector;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.chunk.TerrainHistory;
import dev.keel.netty.KeelSession;
import dev.keel.netty.QuicChannel;
import dev.keel.netty.ServerMetrics;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;

/** Keep the game's channel initializers, FML handshake and login ciphers on both transports. */
public final class LegacyNetwork {
    private static volatile ConfigStore store;
    static Path terrain;
    static volatile ConnectionMetrics.TraceSettings traces;
    static final java.util.Set<Integer> ports = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private LegacyNetwork() {}

    public static void initialize(Path game) {
        Logger log = LogManager.getLogger("Keel");
        KeelLog.install((level, source, message, error) -> {
            String line = source.equals("keel") ? message : "[" + source + "] " + message;
            switch (level) {
                case ERROR: log.error(line, error); break;
                case WARN: log.warn(line, error); break;
                case INFO: log.info(line, error); break;
                case DEBUG: log.debug(line, error); break;
                default: log.trace(line, error); break;
            }
        }, log.isDebugEnabled() ? LogLevel.DEBUG : LogLevel.INFO);
        try {
            store = new ConfigStore(game.resolve("config/keel.properties"));
        } catch (IOException | IllegalArgumentException error) {
            KeelLog.error("Could not read Keel configuration, using defaults", error);
        }
        NativeLibrary.load(game.resolve(".keel/natives"));
        terrain = game.resolve(".keel/terrain");
        KeelConfig settings = settings();
        traces = new ConnectionMetrics.TraceSettings(game.resolve("keel/traces"), (long) settings.traceMaxMegabytes() << 20);
        ConnectionMetrics.setAutoTrace(settings.traceEnabled() ? traces : null);
    }

    public static KeelConfig settings() { return store == null ? KeelConfig.DEFAULTS : store.server(); }

    public static KeelConfig clientSettings() { return store == null ? KeelConfig.DEFAULTS : store.saved(); }

    static ConfigService service(Object server) {
        return new ConfigService(store, edits -> {
            traces = new ConnectionMetrics.TraceSettings(traces.directory(), (long) settings().traceMaxMegabytes() << 20);
            ConnectionMetrics.applySettings(edits, settings(), traces, server == null ? null : metrics(server));
        });
    }

    //? if launchwrapper {
    /*public static io.netty.channel.ChannelPipeline installCipher(io.netty.channel.ChannelPipeline pipeline,
            String before, String name, ChannelHandler handler, javax.crypto.Cipher cipher) {
        if (!(pipeline.channel() instanceof QuicChannel)) return pipeline.addBefore(before, name, handler);
        QuicChannel quic = (QuicChannel) pipeline.channel();
        if (name.equals("decrypt")) quic.enableInboundEncryption(cipher);
        else if (name.equals("encrypt")) quic.enableOutboundEncryption(cipher);
        else throw new IllegalStateException("Unexpected Minecraft cipher handler: " + name);
        return pipeline;
    }
    *///?}

    //? if fabric {
    /*private static final String MANAGER = "field_14158";
    private static final String CHANNEL = "field_11651";
    *///?} else {
    private static final String MANAGER = "field_147333_a";
    private static final String CHANNEL = "field_150746_k";
    //?}

    /** Resolve the two production fields once per login, before vanilla sets up compression. */
    public static Channel loginChannel(Object login) {
        try {
            Object manager = field(login, MANAGER);
            return (Channel) field(manager, CHANNEL);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot resolve the Minecraft login channel", error);
        }
    }

    static Object field(Object instance, String name) throws ReflectiveOperationException {
        for (Class<?> owner = instance.getClass(); owner != null; owner = owner.getSuperclass()) {
            try {
                java.lang.reflect.Field field = owner.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(instance);
            } catch (NoSuchFieldException ignored) {
                // A mod may subclass the vanilla network manager.
            }
        }
        throw new NoSuchFieldException(name);
    }

    public static int threshold(int vanilla, Object login) {
        return KeelSession.active(loginChannel(login)) ? -1 : vanilla;
    }

    // The command receives MinecraftServer while bind receives NetworkSystem.
    // Weak keys let a closed integrated server and its listener disappear together.
    private static final java.util.Map<Object, ServerMetrics> METRICS = new java.util.WeakHashMap<>();

    static synchronized ServerMetrics metrics(Object owner) {
        return METRICS.computeIfAbsent(owner, ignored -> new ServerMetrics());
    }

    public static synchronized void linkListener(Object listener, Object server) {
        METRICS.put(listener, metrics(server));
    }

    public static ChannelFuture bind(ServerBootstrap tcp, Object listener) {
        ServerMetrics metrics = metrics(listener);
        metrics.attach(tcp);
        ChannelFuture bound = tcp.bind().syncUninterruptibly();
        KeelConfig settings = store == null ? settings() : store.startup();
        // Forge TCP and Keel TCP accept on the same listener. Share one history so
        // deltas also work on the LaunchWrapper builds (1.7.10 / 1.12.2).
        if (settings.tcpEnabled() && settings.deltaHistoryEnabled()) {
            new TerrainHistory().attach(bound.channel());
        }
        if (settings == null || !settings.quicEnabled() || !NativeLibrary.isAvailable()
                || !(bound.channel().localAddress() instanceof InetSocketAddress)) return bound;
        InetSocketAddress local = (InetSocketAddress) bound.channel().localAddress();
        int udpPort = settings.quicPort() == 0 ? local.getPort() : settings.quicPort();
        //? if netty40 {
        /*EventLoopGroup loops = tcp.childGroup();
        ChannelHandler handler = handler(tcp, ServerBootstrap.class, "childHandler");
        if (handler == null) return bound;
        *///?} else {
        EventLoopGroup loops = tcp.config().childGroup();
        ChannelHandler handler = tcp.config().childHandler();
        //?}
        QuicServer.Acceptor acceptor = QuicChannel.acceptor(loops,
                new InetSocketAddress(local.getAddress(), udpPort), handler, LegacyNetwork::settings, metrics);
        // ModLauncher 8 loads event classes through the context loader. Netty may lazily
        // start its first worker from a JNI callback with a null context loader.
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        QuicServer server = QuicListeners.open(settings, local.getAddress(), local.getPort(), (peer, host, port) -> {
            Thread thread = Thread.currentThread();
            ClassLoader previous = thread.getContextClassLoader();
            if (previous != null || loader == null) return acceptor.accept(peer, host, port);
            thread.setContextClassLoader(loader);
            try {
                return acceptor.accept(peer, host, port);
            } finally {
                thread.setContextClassLoader(previous);
            }
        });
        if (server != null) {
            ports.add(udpPort);
            bound.channel().closeFuture().addListener(done -> {
                ports.remove(udpPort);
                server.close();
            });
        }
        return bound;
    }

    public static ChannelFuture connect(Bootstrap tcp, InetAddress host, int port) {
        KeelConfig settings = clientSettings();
        if (settings == null) return tcp.connect(host, port);
        //? if netty40 {
        /*ChannelHandler handler = handler(tcp, io.netty.bootstrap.AbstractBootstrap.class, "handler");
        if (handler == null) return tcp.connect(host, port);
        return FallbackConnector.connect(tcp, host, port, settings, handler);
        *///?} else {
        return FallbackConnector.connect(tcp, host, port, settings);
        //?}
    }

    //? if netty40 {
    /*private static final io.netty.util.AttributeKey<Runnable> REGISTRATION =
            dev.keel.netty.NettyTransport.key("keel:pending_registration");

    // NetworkSystem treats an unbound NetworkManager as disconnected. Its tick can run
    // between List.add in the remote initializer and channelActive on the Netty loop.
    public static boolean deferRegistration(java.util.List<Object> managers, Object manager, Channel channel) {
        if (!(manager instanceof ChannelHandler)) return managers.add(manager);
        channel.attr(REGISTRATION).set(() -> managers.add(manager));
        return true;
    }

    // Publish to the game's synchronized list only after the channel, address and
    // handshake state are initialized. A failed initialization never reaches this hook.
    public static void finishRegistration(io.netty.channel.ChannelHandlerContext ctx) {
        Runnable register = ctx.channel().attr(REGISTRATION).getAndRemove();
        if (register != null) register.run();
    }

    // Netty 4.0.10 exposes setters only. Leave the bootstrap untouched if a mod replaces Netty.
    private static ChannelHandler handler(Object bootstrap, Class<?> owner, String name) {
        try {
            java.lang.reflect.Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return (ChannelHandler) field.get(bootstrap);
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.warn("Could not get the Netty initializer, using TCP: " + error);
            return null;
        }
    }
    *///?}
}
