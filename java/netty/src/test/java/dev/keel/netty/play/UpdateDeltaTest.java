package dev.keel.netty.play;

import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.VarInts;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class UpdateDeltaTest {
    @Test void shortScoresRequireNegotiationAndPreserveEveryByte() {
        for (boolean enabled : new boolean[]{false, true}) {
            PlayCompression sender = new PlayCompression(true, false, PlayCompression.LARGE_SPLICE, enabled);
            EmbeddedChannel peer = new EmbeddedChannel(new PlayDecoder(false, PlayCompression.LARGE_SPLICE, enabled));
            try {
                for (int size : new int[]{11, 12, 25, 26, 95, 96}) {
                    for (int i = 0; i < 64; i++) {
                        ByteBuf packet = Unpooled.directBuffer().writeShort(42).skipBytes(2)
                                .writeByte(90).writeZero(size - 3).writeShort(i);
                        byte[] original = ByteBufUtil.getBytes(packet);
                        sender.encode("set_score", packet);
                        assertEquals(42, packet.getShort(0));
                        if (!enabled || size < 12 || size >= 96) {
                            assertArrayEquals(original, ByteBufUtil.getBytes(packet));
                        } else if (i >= 2) {
                            assertEquals(PlayCompression.PATCH, packet.getUnsignedByte(2));
                            assertTrue(packet.readableBytes() < size);
                        }
                        assertTrue(peer.writeInbound(packet));
                        ByteBuf restored = peer.readInbound();
                        try { assertArrayEquals(original, ByteBufUtil.getBytes(restored)); }
                        finally { restored.release(); }
                    }
                }
            } finally { peer.finishAndReleaseAll(); }
        }
    }

    @Test void shortUnrelatedOrDenseUpdatesStayLiteral() {
        PlayCompression sender = new PlayCompression(true, false, PlayCompression.LARGE_SPLICE, true);
        Random random = new Random(521);
        for (String type : new String[]{"set_score", "block_entity_data", "custom_payload"}) {
            byte[] data = new byte[32];
            for (int i = 0; i < 32; i++) {
                if (type.equals("set_score")) random.nextBytes(data);
                data[0] = 17;
                data[31] = (byte) i;
                ByteBuf packet = Unpooled.buffer().writeBytes(data);
                try {
                    sender.encode(type, packet);
                    assertArrayEquals(data, ByteBufUtil.getBytes(packet));
                } finally { packet.release(); }
            }
        }
    }

    @Test void shortSeedCannotBypassNegotiatedMinimum() {
        for (boolean enabled : new boolean[]{false, true}) {
            EmbeddedChannel peer = new EmbeddedChannel(new PlayDecoder(false, PlayCompression.LARGE_SPLICE, enabled));
            try {
                ByteBuf seed = Unpooled.buffer().writeByte(PlayCompression.SEED).writeByte(1)
                        .writeZero(enabled ? 11 : 95);
                assertThrows(CorruptedFrameException.class, () -> peer.writeInbound(seed));
                assertFalse(peer.isActive());
            } finally { peer.finishAndReleaseAll(); }
        }
    }

    @Test void compareStreamBytes() throws Exception {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()));
        for (boolean mod : new boolean[]{false, true}) {
            for (int level : new int[]{6, 3}) {
                for (int mode = 0; mode < 4; mode++) {
                    int before = replay(false, mod, level, mode);
                    int after = replay(true, mod, level, mode);
                    System.out.printf("mod=%s level=%d mode=%d %d -> %d%n", mod, level, mode, before, after);
                    if (mode == 0 || mode == 2) assertEquals(before, after);
                    else assertTrue(after < before);
                }
            }
        }
    }

    private static int replay(boolean enabled, boolean mod, int level, int mode) throws Exception {
        PlayCompression sender = new PlayCompression(true, false, enabled);
        EmbeddedChannel peer = new EmbeddedChannel(new PlayDecoder(true, false, enabled));
        Random rng = new Random(391);
        byte[][] state = new byte[48][384];
        for (byte[] data : state) {
            if (mode == 3) {
                for (int j = 0; j < 30; j++) data[rng.nextInt(data.length)] = (byte) rng.nextInt(16);
            } else rng.nextBytes(data);
        }
        ByteBuf batch = Unpooled.directBuffer();
        try (NativeSession session = NativeSession.client(1, level, level == 6 ? 20 : 22, 24)) {
            for (int tick = 0; tick < 96; tick++) {
                for (int i = 0; i < state.length; i++) {
                    ByteBuf in = Unpooled.buffer().writeShort(42).skipBytes(2);
                    if (mod) {
                        in.writeByte(24).writeByte(10).writeBytes("demo:power".getBytes(StandardCharsets.US_ASCII))
                                .writeLong(i).writeInt(mode == 0 ? 0 : tick);
                    } else {
                        // 1.12.2 tile update with a named root, an integer and a byte array.
                        in.writeByte(9).writeLong(i).writeByte(1).writeByte(10).writeShort(0)
                                .writeByte(3).writeShort(6).writeBytes("energy".getBytes(StandardCharsets.US_ASCII))
                                .writeInt(mode == 0 ? 0 : tick).writeByte(7).writeShort(5)
                                .writeBytes("items".getBytes(StandardCharsets.US_ASCII)).writeInt(state[i].length);
                    }
                    if (mode == 2) rng.nextBytes(state[i]);
                    in.writeBytes(state[i]);
                    if (!mod) in.writeByte(0);
                    byte[] original = ByteBufUtil.getBytes(in);
                    sender.encode(mod ? "custom_payload" : "block_entity_data", in);
                    VarInts.write(batch, in.readableBytes());
                    batch.writeBytes(in, in.readerIndex(), in.readableBytes());
                    assertTrue(peer.writeInbound(in));
                    ByteBuf packet = peer.readInbound();
                    try { assertArrayEquals(original, ByteBufUtil.getBytes(packet)); }
                    finally { packet.release(); }
                }
                session.write(batch.nioBuffer(), 0, batch.readableBytes());
                batch.clear();
            }
            return session.pendingWire();
        } finally {
            batch.release();
            peer.finishAndReleaseAll();
        }
    }

    @Test void negotiatedTagsAndCollisionRecovery() {
        for (boolean enabled : new boolean[]{true, false}) {
            PlayCompression sender = new PlayCompression(true, false, enabled);
            EmbeddedChannel peer = new EmbeddedChannel(new PlayDecoder(true, false, enabled));
            try {
                Random random = new Random(398);
                byte[] data = new byte[2048];
                for (int step = 0; step < 250; step++) {
                    if (step % 8 == 0) random.nextBytes(data);
                    data[0] = 9;
                    for (int i = 0; i < step % 18; i++) data[12 + i * 119]++;
                    ByteBuf packet = Unpooled.directBuffer().writeShort(12).writeBytes(data).skipBytes(2);
                    sender.encode("block_entity_data", packet);
                    assertEquals(2, packet.readerIndex());
                    assertTrue(peer.writeInbound(packet));
                    ByteBuf decoded = peer.readInbound();
                    try { assertArrayEquals(data, ByteBufUtil.getBytes(decoded)); }
                    finally { decoded.release(); }
                }
                for (int tag : new int[]{PlayCompression.SEED, PlayCompression.PATCH}) {
                    ByteBuf packet = Unpooled.buffer().writeByte(tag).writeByte(1);
                    sender.encode("custom_payload", packet);
                    assertEquals(enabled ? 3 : 2, packet.readableBytes());
                    assertTrue(peer.writeInbound(packet));
                    ByteBuf decoded = peer.readInbound();
                    try { assertEquals(tag, decoded.readUnsignedByte()); }
                    finally { decoded.release(); }
                }
            } finally { peer.finishAndReleaseAll(); }
        }
    }

    @Test void rejectMissingHistoryAndExcessOffsets() {
        for (int gap : new int[]{-1, 96, Integer.MAX_VALUE}) {
            EmbeddedChannel peer = new EmbeddedChannel(new PlayDecoder(true, false, true));
            try {
                if (gap >= 0) {
                    assertTrue(peer.writeInbound(Unpooled.buffer().writeByte(PlayCompression.SEED).writeByte(0).writeZero(96)));
                    ((ByteBuf) peer.readInbound()).release();
                }
                ByteBuf packet = Unpooled.buffer().writeByte(PlayCompression.PATCH).writeByte(0);
                VarInts.write(packet, gap);
                packet.writeByte(1);
                assertThrows(CorruptedFrameException.class, () -> peer.writeInbound(packet));
                assertFalse(peer.isActive());
            } finally { peer.finishAndReleaseAll(); }
        }
    }
}
