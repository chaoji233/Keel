package dev.keel.netty.play;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.MessageToMessageDecoder;

import java.util.List;

import static dev.keel.netty.play.PlayCompression.*;

/** Restore exactly one original packet at a time, before vanilla dispatch. */
final class PlayDecoder extends MessageToMessageDecoder<ByteBuf> {
    private static final int READ_LIMIT = 16 << 20;
    private int remaining = READ_LIMIT;
    private EntityCodec entities;
    private LightCodec lights;
    private final int lastTag;
    private final boolean shortUpdates;
    private final boolean legacyLight;
    private UpdateDelta updates;
    private byte[][] prefixes;
    private boolean failed;

    PlayDecoder() {
        this(false);
    }

    PlayDecoder(boolean indexed) {
        this(indexed, false);
    }

    PlayDecoder(boolean indexed, boolean legacyLight) {
        this(indexed, legacyLight, false);
    }

    PlayDecoder(boolean indexed, boolean legacyLight, boolean delta) {
        this(legacyLight, delta ? PATCH : indexed ? PAYLOAD : ESCAPE);
    }

    PlayDecoder(boolean legacyLight, int lastTag) {
        this(legacyLight, lastTag, false);
    }

    PlayDecoder(boolean legacyLight, int lastTag, boolean shortUpdates) {
        this.shortUpdates = shortUpdates;
        this.legacyLight = legacyLight;
        this.lastTag = lastTag;
    }

    @Override public boolean acceptInboundMessage(Object message) {
        if (!(message instanceof ByteBuf)) return false;
        ByteBuf in = (ByteBuf) message;
        int tag = in.isReadable() ? in.getUnsignedByte(in.readerIndex()) : -1;
        return failed || (tag >= ENTITY && tag <= lastTag);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        if (failed) return;
        int tag = in.readUnsignedByte();
        ByteBuf packet = null;
        try {
            if (tag == ESCAPE) {
                if (in.readableBytes() < 2 || in.getUnsignedByte(in.readerIndex()) < ENTITY
                        || in.getUnsignedByte(in.readerIndex()) > lastTag) {
                    throw new CorruptedFrameException("Invalid escaped packet");
                }
                out.add(in.retain());
                return;
            }
            if (tag == DEFINE) {
                int slot = in.readUnsignedByte();
                int length = PayloadIndex.prefixLength(in);
                if (length == 0 || (prefixes != null && prefixes[slot] != null)) {
                    throw new CorruptedFrameException("Invalid payload prefix");
                }
                if (prefixes == null) prefixes = new byte[PayloadIndex.SLOTS][];
                prefixes[slot] = new byte[length];
                in.getBytes(in.readerIndex(), prefixes[slot]);
                out.add(in.retain());
                return;
            }
            if (tag == TILE) {
                packet = TileGzip.decode(ctx, in, remaining);
            } else if (tag >= SEED) {
                if (updates == null) updates = new UpdateDelta(shortUpdates);
                packet = updates.decode(tag, in, ctx.alloc(), remaining);
            } else if (tag == PAYLOAD) {
                int slot = in.readUnsignedByte();
                if (prefixes == null || prefixes[slot] == null || in.readableBytes() > PayloadIndex.MAX_BODY) {
                    throw new CorruptedFrameException("Invalid payload reference");
                }
                int size = prefixes[slot].length + in.readableBytes();
                packet = ctx.alloc().buffer(size, size);
                packet.writeBytes(prefixes[slot]).writeBytes(in);
            } else if (tag == LIGHT) {
                if (lights == null) {
                    lights = new LightCodec(legacyLight);
                }
                packet = lights.decode(in, ctx.alloc(), remaining);
            } else {
                if (entities == null) {
                    entities = new EntityCodec();
                }
                packet = ctx.alloc().buffer(33, 33);
                entities.decode(tag, in, packet);
            }
            remaining -= packet.readableBytes();
            if (remaining < 0 || in.isReadable()) {
                throw new CorruptedFrameException("Excess play data");
            }
            out.add(packet);
            packet = null;
        } catch (RuntimeException failure) {
            failed = true;
            ctx.close();
            if (failure instanceof IndexOutOfBoundsException) {
                throw new CorruptedFrameException("Truncated play record", failure);
            }
            throw failure;
        } finally {
            if (packet != null) {
                packet.release();
            }
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        remaining = READ_LIMIT;
        super.channelReadComplete(ctx);
    }
}
