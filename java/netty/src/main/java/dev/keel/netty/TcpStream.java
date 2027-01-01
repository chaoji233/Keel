package dev.keel.netty;

import dev.keel.core.config.CongestionControl;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeException;
import dev.keel.core.nativeio.NativeSession;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.CoalescingBufferQueue;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.flush.FlushConsolidationHandler;

import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;

/** Keel frames contain the ordinary length-prefixed stream, inside the vanilla ciphers. */
final class TcpStream extends SimpleChannelInboundHandler<ByteBuf> {
    private final NativeSession session;
    private final CongestionControl congestion;
    private boolean ready;

    private TcpStream(NativeSession session, CongestionControl congestion) {
        this.congestion = congestion;
        this.session = session;
    }

    static void install(Channel channel, NativeSession session, boolean server,
                        CongestionControl congestion, boolean batchSmallWrites) throws java.io.IOException {
        TcpStream stream = new TcpStream(session, congestion);
        channel.pipeline().addBefore("splitter", "keel_decode", stream);
        channel.pipeline().addBefore("prepender", "keel_encode", new Encoder(channel, session, batchSmallWrites));
        channel.pipeline().addAfter("keel_encode", "keel_flush", new FlushConsolidationHandler(32, true));
        if (server) stream.activate(channel, true);
    }

    private void activate(Channel channel, boolean server) throws java.io.IOException {
        if (channel instanceof TcpGameChannel) ((TcpGameChannel) channel).congestion(congestion);
        else TcpCongestion.apply(channel, congestion);
        KeelSession.activate(channel, session.capabilities());
        KeelSession.installPacketHandlers(channel, server, "splitter");
        ready = true;
        if (KeelSession.supports(channel, TcpGameChannel.CAPABILITY)) {
            ((TcpGameChannel) channel).negotiate();
        }
        KeelLog.info("Keel TCP " + (server ? "accepted from " : "connected to ") + channel.remoteAddress());
    }

    static int read(NativeSession session, ByteBuf data) throws NativeException {
        ByteBuf direct = contiguous(data);
        try {
            return session.read(direct.nioBuffer(), 0, direct.readableBytes());
        } finally {
            direct.release();
        }
    }

    private static ByteBuf contiguous(ByteBuf data) {
        if (data.isDirect() && data.nioBufferCount() == 1) return data.retain();
        return data.alloc().directBuffer(data.readableBytes()).writeBytes(data, data.readerIndex(), data.readableBytes());
    }

    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
        ByteBuf direct = contiguous(data);
        try {
            ByteBuffer input = direct.nioBuffer();
            do {
                long started = System.nanoTime();
                int size = session.readChunk(input);
                ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
                if (metrics != null) metrics.decoded(System.nanoTime() - started);
                if (!ready && session.peerAccepted()) activate(ctx.channel(), false);
                if (size == 0) return;
                ByteBuf plain = ctx.alloc().directBuffer(size);
                try {
                    plain.writerIndex(session.drainApp(plain.nioBuffer(0, size), 0, size));
                } catch (Exception error) {
                    plain.release();
                    throw error;
                }
                ctx.fireChannelRead(plain);
            } while (input.hasRemaining() && ctx.channel().isOpen());
        } catch (Exception error) {
            ctx.close();
            throw error;
        } finally {
            direct.release();
        }
    }

    static final class Encoder extends ChannelDuplexHandler {
        private static final int BATCH = 256 << 10;
        private final NativeSession session;
        private final CoalescingBufferQueue queue;
        private final boolean batching;
        BurstTimer timer;
        private int writes, flushedWrites, flushedBytes;
        private boolean streaming;

        Encoder(Channel channel, NativeSession session, boolean batching) {
            this.session = session;
            this.batching = batching;
            queue = newQueue(channel);
        }

        @Override public void handlerAdded(ChannelHandlerContext ctx) {
            ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
            if (batching && metrics != null) {
                timer = new BurstTimer(ctx.channel(), () -> flushPending(ctx));
                metrics.burstPriority(timer.priority);
            }
        }

        private static CoalescingBufferQueue newQueue(Channel channel) {
            try {
                return new CoalescingBufferQueue(channel, 8, true);
            } catch (NoSuchMethodError olderNetty) {
                // Minecraft 1.12 ships 4.1.9, before pending-byte accounting was added.
                return new CoalescingBufferQueue(channel, 8);
            }
        }

        @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (!(msg instanceof ByteBuf)) {
                stream(ctx);
                ctx.write(msg, promise);
                return;
            }
            writes++;
            queue.add((ByteBuf) msg, promise);
            if (queue.readableBytes() >= BATCH) stream(ctx);
        }

        // An unflushed write crossing the encoding threshold must stay behind the
        // last flush. The next application flush must also release the streamed data.
        private void stream(ChannelHandlerContext ctx) throws NativeException {
            if (timer != null) timer.drainNow();
            streaming = true;
            writes = 0;
            drain(ctx);
        }

        @Override public void flush(ChannelHandlerContext ctx) throws Exception {
            int bytes = queue.readableBytes();
            if (timer != null && (writes != 0 || streaming)
                    && timer.defer(writes, !streaming && bytes > 0 && bytes <= 4096 && bytes - flushedBytes <= 512)) {
                flushedBytes = bytes;
                flushedWrites = writes;
                return;
            }
            streaming = false;
            writes = flushedWrites = flushedBytes = 0;
            drain(ctx);
            ctx.flush();
        }

        private void flushPending(ChannelHandlerContext ctx) {
            int bytes = flushedBytes;
            writes -= flushedWrites;
            flushedWrites = flushedBytes = 0;
            if (!ctx.channel().isOpen() || bytes == 0) return;
            try {
                encode(ctx, bytes);
                ctx.flush();
            } catch (NativeException | RuntimeException error) {
                ctx.fireExceptionCaught(error);
            }
        }

        @Override public void channelWritabilityChanged(ChannelHandlerContext ctx) {
            if (timer != null && !ctx.channel().isWritable()) timer.drainNow();
            ctx.fireChannelWritabilityChanged();
        }

        @Override public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            if (timer != null) timer.close();
            ctx.close(promise);
        }

        private void drain(ChannelHandlerContext ctx) throws NativeException {
            while (!queue.isEmpty()) encode(ctx, BATCH);
        }

        private void encode(ChannelHandlerContext ctx, int limit) throws NativeException {
            ChannelPromise promise = ctx.newPromise();
            ByteBuf batch = queue.remove(limit, promise);
            ByteBuf wire = null;
            try {
                long started = System.nanoTime();
                ByteBuf input = contiguous(batch);
                int size;
                try {
                    size = session.write(input.nioBuffer(), 0, input.readableBytes());
                } finally {
                    input.release();
                }
                wire = ctx.alloc().directBuffer(size);
                ByteBuffer buffer = wire.nioBuffer(0, size);
                wire.writerIndex(session.drainWire(buffer, 0, size));
                ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
                if (metrics != null) metrics.encoded(System.nanoTime() - started);
                ctx.write(wire, promise).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                wire = null;
            } catch (NativeException | RuntimeException error) {
                promise.tryFailure(error);
                ctx.close();
                throw error;
            } finally {
                batch.release();
                if (wire != null) wire.release();
            }
        }

        @Override public void handlerRemoved(ChannelHandlerContext ctx) {
            if (timer != null) {
                timer.cancel();
                ConnectionMetrics.of(ctx.channel()).burstPriority(null);
            }
            queue.releaseAndFailAll(new ClosedChannelException());
        }
    }
}
