package dev.keel.netty;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.ssl.SslHandler;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Only the two certificate holders can run a probe or request a carrier change. */
final class TcpGameCandidate extends ChannelInboundHandlerAdapter {
    private final TcpGameRoute route;
    private final AtomicInteger pending = new AtomicInteger();
    private boolean interrupted;

    private TcpGameCandidate(TcpGameRoute route) { this.route = route; }

    static void dial(Channel ch, TcpGameRoute route, SslHandler ssl) {
        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override public void channelActive(ChannelHandlerContext ctx) throws Exception {
                ch.writeAndFlush(ch.alloc().buffer(36).writeInt(TcpGameRoute.MAGIC).writeBytes(route.peer()));
                secure(ch, route, ssl);
                ctx.pipeline().remove(this);
            }
            @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
        });
    }

    static void secure(Channel ch, TcpGameRoute route, SslHandler prepared) throws Exception {
        boolean server = route.game.serverSide();
        Exchange exchange = new Exchange(route, ch);
        ch.closeFuture().addListener(done -> exchange.finish());
        ch.config().setOption(ChannelOption.TCP_NODELAY, true);
        TcpCongestion.apply(ch, route.congestion);
        SslHandler ssl = server ? route.identity.tls(true, route.peer()) : prepared;
        ssl.setHandshakeTimeoutMillis(3000);
        ch.pipeline().addLast(new Meter(route, server), new LengthFieldBasedFrameDecoder(16645, 3, 2), ssl, exchange);
        ssl.handshakeFuture().addListener(done -> {
            if (!done.isSuccess()) ch.close();
            else if (!server) exchange.next(ch);
        });
    }

    private static final class Exchange extends ByteToMessageDecoder {
        private final TcpGameRoute route;
        private final ScheduledFuture<?> timeout;
        private final long[] samples = new long[3];
        private int count;
        private int padding;
        private long start;
        private long replayFrom = -1;
        private boolean finished;

        Exchange(TcpGameRoute route, Channel ch) {
            this.route = route;
            timeout = ch.eventLoop().schedule((Runnable) ch::close, 6, TimeUnit.SECONDS);
        }

        void finish() {
            if (finished) return;
            finished = true;
            timeout.cancel(false);
            if (route.game.serverSide()) route.releaseHandshake();
        }

        void next(Channel ch) {
            if (count == samples.length || (count == 0 && route.urgent())) {
                route.begin(ch, samples, replayFrom);
            } else {
                start = System.nanoTime();
                padding = route.probeBytes();
                // Time the last two download replies together so the RTT is paid only once.
                int requests = padding != 0 && count == 1 ? 2 : 1;
                ByteBuf probes = ch.alloc().buffer(requests * 24);
                for (int i = 0; i < requests; i++) probes.writeLong(0).writeLong(count + i).writeLong(padding);
                ch.writeAndFlush(probes);
            }
        }

        @Override protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            if (in.readableBytes() < 24 + padding) return;
            Channel ch = ctx.channel();
            long generation = in.readLong(), offset = in.readLong(), watermark = in.readLong();
            if (!ch.pipeline().get(SslHandler.class).handshakeFuture().isSuccess()) {
                ctx.close();
                return;
            }
            if (generation == 0 && count < samples.length && offset == count && watermark >= 0) {
                if (route.game.serverSide()) {
                    if (watermark != 0 && watermark != TcpGameQuality.BURST) {
                        ctx.close();
                        return;
                    }
                    int size = (int) watermark;
                    // The client already knows the padding length. Piggyback the receive
                    // cursor on the last authenticated reply without another round trip.
                    if (count == samples.length - 1 && route.game.supports(QuicChannel.Route.EARLY_REPLAY)) {
                        replayFrom = route.game.wireBytesReceived();
                    }
                    ctx.writeAndFlush(ch.alloc().buffer(24 + size).writeLong(0).writeLong(count++)
                            .writeLong(replayFrom >= 0 ? replayFrom : size).writeZero(size));
                } else {
                    if (count == samples.length - 1 && route.game.supports(QuicChannel.Route.EARLY_REPLAY)) {
                        replayFrom = watermark;
                    } else if (watermark != padding) {
                        ctx.close();
                        return;
                    }
                    in.skipBytes(padding);
                    samples[count++] = TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start);
                    if (padding != 0 && count == 2) return; // Last reply already requested.
                    padding = 0;
                    next(ch);
                }
                return;
            }
            if (generation <= 0) {
                ctx.close();
                return;
            }
            finish();
            TcpGameCandidate link = new TcpGameCandidate(route);
            ch.pipeline().addLast(link);
            link.run(() -> route.attach(ch, generation, offset, watermark, replayFrom));
            ctx.pipeline().remove(this);
        }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
    }

    private static final class Meter extends ChannelDuplexHandler {
        private final TcpGameRoute route;
        Meter(TcpGameRoute route, boolean server) {
            this.route = route;
            if (!server) route.meter(true, 36);
        }
        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!route.game.serverSide()) route.meter(false, ((ByteBuf) msg).readableBytes());
            ctx.fireChannelRead(msg);
        }
        @Override public void channelReadComplete(ChannelHandlerContext ctx) {
            route.batch(false);
            ctx.fireChannelReadComplete();
        }
        @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (!route.game.serverSide()) route.meter(true, ((ByteBuf) msg).readableBytes());
            ctx.write(msg, promise);
        }
        @Override public void flush(ChannelHandlerContext ctx) {
            route.batch(true);
            ctx.flush();
        }
    }

    private void run(Runnable task) {
        if (route.game.eventLoop().inEventLoop()) task.run();
        else route.game.eventLoop().execute(task);
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf data = (ByteBuf) msg;
        if (route.game.eventLoop().inEventLoop()) {
            route.inbound(ctx.channel(), data);
            return;
        }
        // The TCP listener may accept on a different worker than the original game.
        int cost = Math.max(data.readableBytes(), 256);
        if (pending.addAndGet(cost) <= 16 << 20) {
            try {
                route.game.eventLoop().execute(() -> {
                    try {
                        route.inbound(ctx.channel(), data);
                    } finally {
                        pending.addAndGet(-cost);
                    }
                });
                return;
            } catch (RejectedExecutionException shutdown) {
                // The original game loop has already stopped.
            }
        }
        pending.addAndGet(-cost);
        data.release();
        ctx.close();
    }

    @Override public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        run(() -> route.pressure(ctx.channel()));
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        interrupted = cause instanceof IOException;
        ctx.close();
    }

    @Override public void channelInactive(ChannelHandlerContext ctx) {
        run(() -> route.failed(ctx.channel(), interrupted));
    }
}
