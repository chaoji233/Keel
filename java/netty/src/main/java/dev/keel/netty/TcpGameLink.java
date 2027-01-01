package dev.keel.netty;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.ReadTimeoutHandler;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Physical sockets have no Minecraft handlers. A replacement must pass mutual TLS first. */
final class TcpGameLink extends ChannelDuplexHandler {
    private static final int MAGIC = 0x004b5231; // Zero cannot start a Minecraft handshake.
    private final TcpGameChannel game;
    private final boolean tls;
    private boolean failed;

    TcpGameLink(TcpGameChannel game, boolean tls) {
        this.game = game;
        this.tls = tls;
    }

    static void accept(Channel ch, Map<ByteBuffer, TcpGameChannel> sessions, TcpGameRoute.Listener routes, Runnable login) {
        ch.pipeline().addLast("keel_preface_timeout", new ReadTimeoutHandler(10));
        ch.pipeline().addLast(new ByteToMessageDecoder() {
            @Override protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                int start = in.readerIndex();
                if (in.getByte(start) != 0) {
                    ctx.pipeline().remove("keel_preface_timeout");
                    login.run();
                    ctx.pipeline().remove(this);
                    return;
                }
                if (in.readableBytes() < 36) return;
                int magic = in.readInt();
                if (magic != MAGIC && magic != TcpGameRoute.MAGIC) {
                    ctx.close();
                    return;
                }
                byte[] key = new byte[32];
                in.readBytes(key);
                if (magic == TcpGameRoute.MAGIC) {
                    ctx.pipeline().remove("keel_preface_timeout");
                    routes.accept(ch, ByteBuffer.wrap(key));
                    ctx.pipeline().remove(this);
                    return;
                }
                TcpGameChannel game = sessions.get(ByteBuffer.wrap(key));
                if (game == null || !game.resumable() || game.parent() != ch.parent()) {
                    ctx.close();
                    return;
                }
                ctx.pipeline().remove("keel_preface_timeout");
                secure(ch, game, 0);
                ctx.pipeline().remove(this);
            }
            @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
        });
    }

    static void dial(Channel ch, TcpGameChannel game, long generation) {
        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override public void channelActive(ChannelHandlerContext ctx) throws Exception {
                ch.writeAndFlush(ch.alloc().buffer(36).writeInt(MAGIC).writeBytes(game.peer()));
                secure(ch, game, generation);
                ctx.pipeline().remove(this);
            }
            @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
        });
    }

    private static void secure(Channel ch, TcpGameChannel game, long number) throws Exception {
        boolean server = number == 0;
        ch.config().setOption(ChannelOption.TCP_NODELAY, true);
        ch.config().setAutoRead(true);
        SslHandler ssl = game.identity().tls(server, game.peer());
        ScheduledFuture<?> timeout = ch.eventLoop().schedule((Runnable) ch::close, 4, TimeUnit.SECONDS);
        ch.closeFuture().addListener(done -> timeout.cancel(false));
        // Keep unauthenticated traffic out of the player's counters.
        Wire wire = new Wire(game, server);
        // Older Netty JDK engines stall when one read contains multiple TLS 1.3 handshake records.
        // TLSCiphertext has a five-byte header and at most 2^14 + 256 bytes of payload.
        ch.pipeline().addLast(wire, new LengthFieldBasedFrameDecoder(5 + 16384 + 256, 3, 2),
                ssl, new ByteToMessageDecoder() {
            @Override protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                if (in.readableBytes() < 16) return;
                long generation = in.readLong();
                long offset = in.readLong();
                if (!ssl.handshakeFuture().isSuccess() || generation <= 0 || (!server && generation != number)) {
                    ctx.close();
                    return;
                }
                timeout.cancel(false);
                ch.config().setAutoRead(false);
                wire.commit();
                TcpGameLink link = new TcpGameLink(game, true);
                ch.pipeline().addLast(link);
                link.run(() -> game.replace(ch, generation, offset));
                ctx.pipeline().remove(this);
            }
            @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { ctx.close(); }
        });
        ssl.handshakeFuture().addListener(done -> {
            if (!done.isSuccess()) ch.close();
            else if (!server) ch.writeAndFlush(ch.alloc().buffer(16).writeLong(number).writeLong(game.cursor()));
        });
    }

    private static final class Wire extends ChannelDuplexHandler {
        private final TcpGameChannel game;
        private int tx, rx;
        private boolean committed;

        Wire(TcpGameChannel game, boolean server) {
            this.game = game;
            if (server) rx = 36;
            else tx = 36;
        }

        void commit() {
            committed = true;
            game.wire(true, tx);
            game.wire(false, rx);
            game.batch(true);
            game.batch(false);
        }

        @Override public void channelReadComplete(ChannelHandlerContext ctx) {
            if (committed) game.batch(false);
            ctx.fireChannelReadComplete();
        }

        @Override public void flush(ChannelHandlerContext ctx) {
            if (committed) game.batch(true);
            ctx.flush();
        }

        @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
            int size = ((ByteBuf) msg).readableBytes();
            if (committed) game.wire(false, size);
            else rx += size;
            ctx.fireChannelRead(msg);
        }

        @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            int size = ((ByteBuf) msg).readableBytes();
            if (committed) game.wire(true, size);
            else tx += size;
            ctx.write(msg, promise);
        }
    }

    private void run(Runnable action) {
        EventLoop loop = game.eventLoop();
        if (loop.inEventLoop()) action.run();
        else loop.execute(action);
    }

    @Override public void channelRead(ChannelHandlerContext ctx, Object msg) {
        ByteBuf data = (ByteBuf) msg;
        if (!tls) game.wire(false, data.readableBytes());
        run(() -> game.inbound(ctx.channel(), data));
    }

    @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!tls) game.wire(true, ((ByteBuf) msg).readableBytes());
        ctx.write(msg, promise);
    }

    @Override public void channelReadComplete(ChannelHandlerContext ctx) {
        if (!tls) game.batch(false);
        run(() -> game.readComplete(ctx.channel()));
    }

    @Override public void flush(ChannelHandlerContext ctx) {
        if (!tls) game.batch(true);
        ctx.flush();
    }

    @Override public void channelWritabilityChanged(ChannelHandlerContext ctx) {
        run(() -> game.pressure(ctx.channel()));
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        failed = cause instanceof IOException;
        ctx.close();
    }

    @Override public void channelInactive(ChannelHandlerContext ctx) {
        run(() -> game.lost(ctx.channel(), failed));
    }
}
