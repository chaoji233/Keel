package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.EventLoop;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

/** 4.0 cannot clone a bootstrap onto a specific loop. Start TCP only after releasing QUIC. */
public final class FallbackConnector extends DefaultChannelPromise {
    private volatile Channel selected;
    private boolean claimed;

    private FallbackConnector(Channel quic, EventLoop loop) {
        super(quic, loop);
        selected = quic;
    }

    @Override public Channel channel() { return selected; }

    private boolean claim() {
        claimed = setUncancellable();
        return claimed;
    }

    public static ChannelFuture connect(Bootstrap tcp, InetAddress host, int port, KeelConfig settings,
                                        ChannelHandler handler) {
        if (!settings.clientQuicEnabled() || !NativeLibrary.isAvailable()) return tcp.connect(host, port);
        EventLoop loop = tcp.group().next();
        int udpPort = settings.quicPort() == 0 ? port : settings.quicPort();
        QuicChannel quic = QuicChannel.client(loop, new InetSocketAddress(host, udpPort), handler);
        FallbackConnector result = new FallbackConnector(quic, loop);
        loop.execute(() -> {
            ChannelFuture attempt = quic.start(settings, result::claim);
            result.addListener(done -> { if (done.isCancelled()) quic.close(); });
            java.util.concurrent.ScheduledFuture<?> deadline = loop.schedule(() -> {
                if (!attempt.isDone()) quic.close();
            }, settings.automaticProtocol() ? settings.tcpDelayMillis() : settings.quicTimeoutMillis(), TimeUnit.MILLISECONDS);
            attempt.addListener(done -> {
                deadline.cancel(false);
                if (done.isSuccess()) {
                    result.trySuccess();
                } else if (result.claimed) {
                    // Never initialize the same Minecraft connection twice.
                    result.tryFailure(done.cause());
                } else if (result.setUncancellable()) {
                    try {
                        ChannelFuture socket = tcp.connect(host, port);
                        result.selected = socket.channel();
                        socket.addListener(fallback -> {
                            if (fallback.isSuccess()) result.trySuccess();
                            else result.tryFailure(fallback.cause());
                        });
                    } catch (RuntimeException error) {
                        result.tryFailure(error);
                    }
                }
            });
        });
        return result;
    }
}
