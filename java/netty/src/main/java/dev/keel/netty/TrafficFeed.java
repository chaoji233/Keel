package dev.keel.netty;

import dev.keel.core.nativeio.NativeSession;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.CorruptedFrameException;

/** Negotiated HUD control records. Only the server thread can authorize a snapshot. */
public final class TrafficFeed extends SimpleChannelInboundHandler<ByteBuf> {
    private static final int MARKER = 0xfdffffff; // VarInt -3 followed by 0x0f
    private static final int SIZE = 2 * Integer.BYTES + 6 * Long.BYTES;
    private static final int UPDATE_SECONDS = 5;
    private final boolean server;
    private volatile boolean subscribed;
    private volatile ServerTraffic.Snapshot latest;
    // Server thread only. Zero means no snapshot is currently displayed.
    private int remaining;

    private TrafficFeed(boolean server) {
        this.server = server;
    }

    public static void install(Channel channel, boolean server) {
        install(channel, server, "splitter");
    }

    static void install(Channel channel, boolean server, String after) {
        if (KeelSession.supports(channel, NativeSession.CAPABILITY_SERVER_TRAFFIC)) {
            channel.pipeline().addAfter(after, "keel_traffic", new TrafficFeed(server));
            // A save may have raced the hello. Never send an extension to an older peer.
            ServerMetrics owner = server ? ServerMetrics.of(channel) : null;
            if (owner != null && owner.allowed() != QuicChannel.Route.AUTO) sendPolicy(channel, owner.allowed());
        }
    }

    /** A one-byte server record is independent of HUD subscription. */
    static void sendPolicy(Channel channel, int allowed) {
        if (!KeelSession.supports(channel, QuicChannel.Route.CAPABILITY | QuicChannel.Route.SERVER_POLICY)
                || channel.pipeline().get(TrafficFeed.class) == null) return;
        ByteBuf frame = frame(channel, 1);
        if (frame != null) send(channel, frame.writeByte(allowed));
    }

    /** Called on the client thread. Changing HUD visibility sends a single toggle. */
    public static ServerTraffic.Snapshot view(Channel channel, boolean visible) {
        TrafficFeed feed = channel.pipeline().get(TrafficFeed.class);
        if (feed == null || feed.server) return null;
        if (feed.subscribed != visible) {
            ByteBuf frame = frame(channel, 1);
            if (frame == null) return null;
            feed.subscribed = visible;
            if (!visible) feed.latest = null;
            send(channel, frame.writeBoolean(visible));
        }
        return visible ? feed.latest : null;
    }

    /** Called once per second. Revocation bypasses the normal five-second cadence. */
    public static void publish(Channel channel, boolean operator, ServerTraffic.Snapshot snapshot) {
        TrafficFeed feed = channel.pipeline().get(TrafficFeed.class);
        if (feed == null || !feed.server || !channel.isWritable()) return;
        if (!feed.subscribed) {
            feed.remaining = 0;
            return;
        }
        if (!operator && feed.remaining == 0) return;
        if (operator && feed.remaining > 1) {
            feed.remaining--;
            return;
        }
        ByteBuf frame = frame(channel, operator ? SIZE : 0);
        if (frame == null) return;
        if (operator) {
            frame.writeInt(snapshot.online).writeInt(snapshot.optimized)
                    .writeLong(snapshot.rx).writeLong(snapshot.tx)
                    .writeLong(snapshot.vanillaRx).writeLong(snapshot.vanillaTx)
                    .writeLong(snapshot.rate).writeLong(snapshot.vanillaRate);
        }
        feed.remaining = operator ? UPDATE_SECONDS : 0;
        send(channel, frame);
    }

    private static ByteBuf frame(Channel channel, int size) {
        if (!channel.isActive()) return null;
        return channel.alloc().buffer(6 + size).writeByte(5 + size).writeInt(MARKER).writeByte(15);
    }

    private static void send(Channel channel, ByteBuf frame) {
        ChannelHandlerContext ctx = channel.pipeline().context("prepender");
        if (ctx == null) frame.release();
        else ctx.writeAndFlush(frame).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
    }

    @Override
    public boolean acceptInboundMessage(Object message) {
        if (!(message instanceof ByteBuf)) return false;
        ByteBuf in = (ByteBuf) message;
        int start = in.readerIndex();
        return in.readableBytes() >= 5 && in.getInt(start) == MARKER && in.getByte(start + 4) == 15;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf in) {
        in.skipBytes(5);
        if (server && in.readableBytes() == 1 && in.getUnsignedByte(in.readerIndex()) <= 1) {
            subscribed = in.readBoolean();
        } else if (!server && in.readableBytes() == 1 && ctx.channel() instanceof QuicChannel
                && KeelSession.supports(ctx.channel(), QuicChannel.Route.CAPABILITY | QuicChannel.Route.SERVER_POLICY)) {
            int allowed = in.readUnsignedByte();
            if (allowed > QuicChannel.Route.AUTO) throw new CorruptedFrameException("Invalid transport policy");
            ((QuicChannel) ctx.channel()).route().policy(allowed);
        } else if (!server && !in.isReadable()) {
            latest = null;
        } else if (!server && in.readableBytes() == SIZE) {
            if (subscribed) {
                latest = new ServerTraffic.Snapshot(in.readInt(), in.readInt(), in.readLong(), in.readLong(),
                        in.readLong(), in.readLong(), in.readLong(), in.readLong());
            }
        } else {
            throw new CorruptedFrameException("Invalid Keel traffic record");
        }
    }
}
