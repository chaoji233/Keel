package dev.keel.netty.play;

import dev.keel.netty.NettyTransport;
import dev.keel.netty.VarInts;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.handler.codec.CorruptedFrameException;

import static dev.keel.netty.play.PlayCompression.*;

/** Connection-local prediction of serialized updates. No assumptions about NBT or mod schemas. */
final class UpdateDelta {
    static final int MIN = 96;
    private static final int SHORT_MIN = 12;
    private static final int MAX = 2048;
    private static final int LARGE_MAX = 16384;
    private static final int LARGE_SLOTS = 32;
    private static final int CHANGES = 16;
    private static final int SLOTS = 256 + LARGE_SLOTS;
    private final byte[][] slots = new byte[SLOTS][];
    private final int minimum;

    UpdateDelta(boolean shortUpdates) {
        minimum = shortUpdates ? SHORT_MIN : MIN;
    }

    static final class Sender {
        private final byte[][] slots = new byte[SLOTS][];
        private final boolean[] defined = new boolean[SLOTS];
        private final byte[] debt = new byte[SLOTS];
        private final int[] offsets = new int[CHANGES];
        private final byte[] changes = new byte[CHANGES];
        private final boolean extended;

        Sender(boolean extended) {
            this.extended = extended;
        }

        boolean encode(ByteBuf packet, boolean payload, boolean score) {
            int size = packet.readableBytes();
            if (size < (score ? SHORT_MIN : MIN) || size > (extended ? LARGE_MAX : MAX)) return false;
            int start = packet.readerIndex();
            // Include the channel and a likely target address. Collisions only affect prediction.
            int prefix = NettyTransport.FIXED_ENTITY_IDS ? 11 : 9;
            int skip = -1;
            if (payload) {
                int name = packet.getUnsignedByte(start + 1);
                if (name == 0 || name > 127 || name + 12 > size) return false;
                prefix = name + (NettyTransport.FIXED_ENTITY_IDS ? 12 : 10);
                // The FML short body length changes on every resize. Keep it in the patch only.
                if (extended && NettyTransport.FIXED_ENTITY_IDS) skip = name + 2;
            }
            boolean large = size > MAX;
            // Compare successive scores of equal size, including changes to the holder.
            // No world state or assumptions about the encoding of the value are needed.
            if (score) prefix = 1;
            int hash = extended && !score ? 1 : size;
            for (int i = 0; i < prefix; i++) {
                if (i == skip) i += 2;
                hash = 31 * hash + packet.getByte(start + i);
            }
            int slot = (hash * 0x9e3779b9) >>> 24;
            if (large) slot = 256 + (slot & (LARGE_SLOTS - 1));
            if (debt[slot] < 0) {
                debt[slot]++;
                return false;
            }
            byte[] previous = slots[slot];
            if (previous == null) return observe(packet, slot);
            int count = 0;
            if (previous.length == size) {
                for (int i = 0; i < size; i++) {
                    byte value = packet.getByte(start + i);
                    if (value == previous[i]) continue;
                    if (count == CHANGES || (score && count >= size / 4)) return observe(packet, slot);
                    offsets[count] = i;
                    changes[count++] = (byte) (value - previous[i]);
                }
                if (count == 0 && !defined[slot]) return false;
            } else {
                if (!extended || score || previous.length < MIN) return observe(packet, slot);
                // A single insertion, deletion or replacement. Copy both unchanged ends.
                int limit = Math.min(previous.length, size);
                int head = 0, tail = 0;
                while (head < limit && previous[head] == packet.getByte(start + head)) head++;
                while (tail < limit - head && previous[previous.length - tail - 1]
                        == packet.getByte(start + size - tail - 1)) tail++;
                if (head + tail < size - size / 4 || head + tail < previous.length - previous.length / 4) {
                    return observe(packet, slot);
                }
                if (!defined[slot]) return seed(packet, slot, large);
                byte[] current = new byte[size];
                packet.getBytes(start, current);
                packet.writerIndex(start).writeByte(large ? LARGE_SPLICE : SPLICE).writeByte(slot);
                VarInts.write(packet, head);
                VarInts.write(packet, tail);
                packet.writeBytes(current, head, size - head - tail);
                slots[slot] = current;
                debt[slot] = 0;
                return true;
            }

            if (!defined[slot]) return seed(packet, slot, large);
            packet.writerIndex(start).writeByte(large ? LARGE_PATCH : PATCH).writeByte(slot);
            int next = 0;
            for (int i = 0; i < count; i++) {
                int pos = offsets[i];
                VarInts.write(packet, pos - next);
                packet.writeByte(changes[i]);
                previous[pos] += changes[i];
                next = pos + 1;
            }
            debt[slot] = 0;
            return true;
        }

        private boolean observe(ByteBuf packet, int slot) {
            defined[slot] = false;
            byte[] previous = slots[slot];
            if (previous == null || previous.length != packet.readableBytes()) {
                previous = new byte[packet.readableBytes()];
                slots[slot] = previous;
            }
            packet.getBytes(packet.readerIndex(), previous);
            return false;
        }

        private boolean seed(ByteBuf packet, int slot, boolean large) {
            // Each seed costs two extra bytes. Any successful patch repays both seeds.
            // If both seeds went unused, leave eight candidates to Zstd before probing again.
            if (extended && debt[slot] >= 4) {
                slots[slot] = null;
                debt[slot] = -7;
                return false;
            }
            if (packet.maxWritableBytes() < 2) return false;
            observe(packet, slot);
            packet.writerIndex(packet.readerIndex()).writeByte(large ? LARGE_SEED : SEED)
                    .writeByte(slot).writeBytes(slots[slot]);
            defined[slot] = true;
            if (extended) debt[slot] += 2;
            return true;
        }
    }

    ByteBuf decode(int tag, ByteBuf in, ByteBufAllocator alloc, int remaining) {
        boolean large = tag == LARGE_SEED || tag == LARGE_PATCH || tag == LARGE_SPLICE;
        int slot = in.readUnsignedByte() + (large ? 256 : 0);
        if (slot >= slots.length) throw new CorruptedFrameException("Invalid large update slot");
        if (tag == SEED || tag == LARGE_SEED) {
            int size = in.readableBytes();
            validate(size, large, remaining);
            if (in.getByte(in.readerIndex()) < 0) throw new CorruptedFrameException("Invalid update ID");
            slots[slot] = new byte[size];
            in.getBytes(in.readerIndex(), slots[slot]);
            return in.readSlice(size).retain();
        }
        byte[] data = slots[slot];
        if (data == null) throw new CorruptedFrameException("Invalid update slot");
        if (tag == SPLICE || tag == LARGE_SPLICE) {
            int head = VarInts.readCanonical(in);
            int tail = VarInts.readCanonical(in);
            if (head < 0 || tail < 0 || head > data.length || tail > data.length - head) {
                throw new CorruptedFrameException("Overlapping update ranges");
            }
            int size = head + in.readableBytes() + tail;
            validate(size, large, remaining);
            byte[] current = new byte[size];
            System.arraycopy(data, 0, current, 0, head);
            in.readBytes(current, head, in.readableBytes());
            System.arraycopy(data, data.length - tail, current, size - tail, tail);
            slots[slot] = data = current;
        } else {
            validate(data.length, large, remaining);
            int next = 0;
            for (int i = 0; in.isReadable(); i++) {
                int gap = VarInts.readCanonical(in);
                if (i >= CHANGES || gap < 0 || gap >= data.length - next) {
                    throw new CorruptedFrameException("Invalid update offset");
                }
                next += gap;
                data[next++] += in.readByte();
            }
        }
        if (data[0] < 0) throw new CorruptedFrameException("Invalid update ID");
        return alloc.buffer(data.length, data.length).writeBytes(data);
    }

    private void validate(int size, boolean large, int remaining) {
        if (size > remaining || size < (large ? MAX + 1 : minimum) || size > (large ? LARGE_MAX : MAX)) {
            throw new CorruptedFrameException("Invalid update size");
        }
    }
}
