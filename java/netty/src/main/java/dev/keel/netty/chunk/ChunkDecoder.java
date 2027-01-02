package dev.keel.netty.chunk;

import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.KeelSession;
import dev.keel.netty.chunk.codec.DeltaCodec;
import dev.keel.netty.chunk.codec.PaletteCodec;
import dev.keel.netty.chunk.storage.TerrainStore;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.MessageToMessageDecoder;

import java.util.List;
import java.util.zip.CRC32;

import static dev.keel.netty.chunk.ChunkDictionary.BLOCK_SIZE;

/** Client-side inverse transform. Input consists of complete packets from the length splitter. */
final class ChunkDecoder extends MessageToMessageDecoder<ByteBuf> {
    private static final int READ_BUDGET = 16 << 20;
    private final ChunkStats stats;
    private final TerrainSnapshot snapshot;
    private final boolean heightmaps;
    private final boolean extended;
    private final ChunkCache.Format format;
    private final PaletteCodec palette = new PaletteCodec();
    private final CRC32 checksum = new CRC32();
    private ChunkDictionary dictionary;
    private int[] diskTokens;
    private AnvilLayers layers;
    private int remaining = READ_BUDGET;
    private boolean failed;

    ChunkDecoder(ChunkStats stats, TerrainSnapshot snapshot) {
        this(stats, snapshot, false);
    }

    ChunkDecoder(ChunkStats stats, TerrainSnapshot snapshot, boolean heightmaps) {
        this(stats, snapshot, heightmaps, false);
    }

    ChunkDecoder(ChunkStats stats, TerrainSnapshot snapshot, boolean heightmaps, boolean extended) {
        this(stats, snapshot, heightmaps, extended, null);
    }

    ChunkDecoder(ChunkStats stats, TerrainSnapshot snapshot, boolean heightmaps, boolean extended, ChunkCache.Format format) {
        this.format = format;
        this.extended = extended;
        this.snapshot = snapshot;
        this.stats = stats;
        this.heightmaps = heightmaps;
    }

    @Override public boolean acceptInboundMessage(Object message) {
        if (!(message instanceof ByteBuf)) return false;
        ByteBuf in = (ByteBuf) message;
        stats.originalAnvilSize = 0;
        int start = in.readerIndex();
        // Let Netty pass ordinary packets through without a retain/release pair.
        return failed || (in.readableBytes() >= 5 && in.getInt(start) == -1 && in.getByte(start + 4) == 0x0f);
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        if (failed) return;
        try {
            long start = System.nanoTime();
            out.add(restore(ctx, in));
            stats.transformed(System.nanoTime() - start);
        } catch (RuntimeException error) {
            failed = true;
            ctx.close();
            throw error;
        }
    }

    private ByteBuf restore(ChannelHandlerContext ctx, ByteBuf in) {
        int encoded = in.readableBytes();
        if (encoded < ChunkCache.HEADER) {
            throw new CorruptedFrameException("Truncated chunk record");
        }
        in.skipBytes(5);
        int size = in.readInt();
        int expected = in.readInt();
        if (!ChunkCache.eligible(size) || size > remaining) {
            throw new CorruptedFrameException("Chunk output limit exceeded");
        }
        int table = in.readUnsignedShort();
        boolean layered = (table & ChunkCache.LAYERS) != 0;
        if (layered) {
            if (format != ChunkCache.Format.ANVIL || !ChunkCache.supportsLayers(ctx.channel())
                    || (table & (ChunkHeader.HEIGHTMAP | ChunkHeader.COMPACT)) != 0) {
                throw new CorruptedFrameException("Unexpected Anvil layers");
            }
            table &= ~ChunkCache.LAYERS;
        }
        int flags = table & (ChunkHeader.HEIGHTMAP | ChunkHeader.COMPACT);
        if (flags != 0 && (!heightmaps || (flags & ChunkHeader.HEIGHTMAP) == 0)) {
            throw new CorruptedFrameException("Unexpected chunk header flags");
        }
        boolean revisit = (table & ChunkCache.REVISIT) != 0;
        if (revisit && (!extended || flags != 0)) {
            throw new CorruptedFrameException("Unexpected chunk revisit");
        }
        int count = table & ~(flags | ChunkCache.REVISIT);
        int minimum = revisit ? count + Integer.BYTES : count * ChunkCache.TOKEN_BYTES;
        if (count == 0 || count > ChunkLayout.MAX_PARTS || in.readableBytes() < minimum) {
            throw new CorruptedFrameException("Truncated chunk table");
        }
        ByteBuf tokens = revisit ? in : in.readSlice(count * ChunkCache.TOKEN_BYTES);
        remaining -= size;
        if (dictionary == null) {
            dictionary = new ChunkDictionary(extended);
        }
        ByteBuf packet = ctx.alloc().buffer(size, size);
        boolean complete = false;
        try {
            byte[][] remember = snapshot != null && snapshot.active() ? new byte[count][] : null;
            int hits = 0;
            int persistentHits = 0;
            int patches = 0;
            int previous = 0;
            checksum.reset();
            for (int i = 0; i < count; i++) {
                int descriptor;
                int id;
                byte[] bytes;
                if (revisit) {
                    int tag = tokens.isReadable() ? tokens.readUnsignedByte() : -1;
                    if (tag < 0 || tag > 3 || (tag < 2 ? i == 0 : tokens.readableBytes() < 4)) {
                        throw new CorruptedFrameException("Invalid chunk revisit token");
                    }
                    id = tag < 2 ? previous + 1 : tokens.readInt();
                    previous = id;
                    bytes = dictionary.resolve(id);
                    descriptor = bytes.length | ((tag & 1) == 0 ? 0 : ChunkLayout.PERSIST);
                } else {
                    descriptor = tokens.readUnsignedShort();
                    id = tokens.readInt();
                    bytes = null;
                }
                int length = descriptor & ~(ChunkLayout.PERSIST | ChunkLayout.PALETTE | ChunkLayout.DELTA);
                boolean terrain = (descriptor & ChunkLayout.PERSIST) != 0;
                if (length < 1 || length > BLOCK_SIZE || length > packet.writableBytes()
                        || (terrain && length < TerrainStore.MIN_BYTES)) {
                    throw new CorruptedFrameException("Invalid chunk range");
                }
                if (i == 0 && flags != 0) {
                    if (descriptor != length || id != 0 || in.readableBytes() < length) {
                        throw new CorruptedFrameException("Expected predicted header literal");
                    }
                    bytes = new byte[length];
                    in.readBytes(bytes);
                    ChunkHeader.restore(bytes, (flags & ChunkHeader.COMPACT) != 0, size, format);
                    dictionary.acceptLiteral(bytes);
                } else if (bytes == null) {
                    bytes = readBlock(in, length, descriptor, id);
                }
                if ((descriptor & ChunkLayout.DELTA) != 0) {
                    patches++;
                } else if (id != 0) {
                    hits++;
                    if (id < 0) {
                        persistentHits++;
                    }
                }
                if (terrain && remember != null) {
                    remember[i] = bytes;
                    // Only exact disk references can reuse an already verified
                    // content digest. A patch always creates a new literal.
                    if (id < 0 && diskTokens == null) diskTokens = new int[ChunkLayout.MAX_PARTS];
                    if (diskTokens != null) diskTokens[i] = (descriptor & ChunkLayout.DELTA) == 0 ? id : 0;
                }
                checksum.update(bytes);
                packet.writeBytes(bytes);
            }
            if (packet.readableBytes() != size || in.isReadable() || expected != (int) checksum.getValue()) {
                throw new CorruptedFrameException("Inconsistent chunk record");
            }
            if (layered) {
                if (layers == null) layers = new AnvilLayers();
                if (packet.getUnsignedByte(0) == 33 && !KeelSession.supports(ctx.channel(), NativeSession.CAPABILITY_SINGLE_LAYERS)) {
                    throw new CorruptedFrameException("Unexpected single chunk layers");
                }
                int raw = AnvilLayers.rawSize(packet);
                if (raw > remaining) throw new CorruptedFrameException("Anvil layer budget exceeded");
                remaining -= raw;
                size = AnvilLayers.originalSize(packet);
                ByteBuf restored = layers.unpack(packet, raw);
                packet.release();
                packet = restored;
                stats.originalAnvilSize = size;
            }
            if (remember != null) {
                snapshot.observe(ChunkLayout.cell(packet, format), remember, diskTokens);
            }
            stats.record(count, hits, persistentHits, patches, size - encoded, dictionary.retainedBytes());
            complete = true;
            return packet;
        } finally {
            if (!complete) {
                packet.release();
            }
        }
    }

    private byte[] readBlock(ByteBuf in, int length, int descriptor, int id) {
        boolean terrain = (descriptor & ChunkLayout.PERSIST) != 0;
        boolean spatial = (descriptor & ChunkLayout.PALETTE) != 0;
        boolean patch = (descriptor & ChunkLayout.DELTA) != 0;
        if (spatial && (!terrain || id != 0 || patch)) {
            throw new CorruptedFrameException("Expected palette literal");
        }
        byte[] bytes;
        if (patch) {
            if (!terrain || id == 0) {
                throw new CorruptedFrameException("Expected terrain delta reference");
            }
            byte[] base = resolve(id, true);
            if (base.length < TerrainStore.MIN_BYTES) {
                throw new CorruptedFrameException("Invalid terrain delta base");
            }
            bytes = DeltaCodec.decode(in, base, length);
        } else if (id != 0) {
            bytes = resolve(id, terrain);
            if (bytes.length != length) {
                throw new CorruptedFrameException("Wrong chunk block length");
            }
            return bytes;
        } else if (spatial) {
            bytes = palette.decode(in, length, format == ChunkCache.Format.PALETTED);
        } else {
            if (in.readableBytes() < length) {
                throw new CorruptedFrameException("Truncated chunk literal");
            }
            bytes = new byte[length];
            in.readBytes(bytes);
        }
        // References leave the FIFO unchanged. Patched bytes enter it as a new literal.
        dictionary.acceptLiteral(bytes);
        return bytes;
    }

    private byte[] resolve(int id, boolean terrain) {
        if (id < 0 && (!terrain || snapshot == null)) {
            throw new CorruptedFrameException("Unexpected persistent reference");
        }
        return id < 0 ? snapshot.resolve(id) : dictionary.resolve(id);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        remaining = READ_BUDGET;
        super.channelReadComplete(ctx);
    }
}
