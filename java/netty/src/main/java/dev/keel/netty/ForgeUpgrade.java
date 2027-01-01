package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.netty.chunk.ChunkCache;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;

import java.nio.charset.StandardCharsets;

/** TCP stream negotiation during the initial Forge REGISTER exchange on protocols 5 and 340. */
public final class ForgeUpgrade {
    private static final byte[] REGISTER = "REGISTER".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HANDSHAKE = "FML|HS".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STREAM_OFFER = "\0Keel|ZS1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STREAM_ANSWER = "\0Keel|ZC1".getBytes(StandardCharsets.US_ASCII);
    private final KeelConfig config;
    private final boolean server;
    private boolean offered;

    private ForgeUpgrade(boolean server, KeelConfig config) {
        this.server = server;
        this.config = config;
    }

    public static ForgeUpgrade start(Channel channel, boolean server, KeelConfig config) {
        return !(channel instanceof QuicChannel) && config != null && (server ? config.tcpEnabled() : config.clientTcpEnabled())
                && NativeLibrary.isAvailable() ? new ForgeUpgrade(server, config) : null;
    }

    /** Called only for pre-join payloads. The REGISTER packets themselves always use vanilla framing. */
    public void payload(Channel channel, ByteBuf data, boolean outbound) {
        // The server offers on its outgoing list. The client answers on its own list.
        boolean fromServer = server == outbound;
        if (fromServer == offered) return;
        int start = data.readerIndex();
        int length = data.readableBytes();
        boolean anvil = ChunkCache.format(channel) == ChunkCache.Format.ANVIL;
        int prefix = anvil ? 12 : 10;
        int id = fromServer ? (anvil ? 63 : 24) : (anvil ? 23 : 9);
        if (length < prefix + HANDSHAKE.length + 1 || data.getUnsignedByte(start) != id
                || data.getUnsignedByte(start + 1) != REGISTER.length || !matches(data, start + 2, REGISTER)
                || !matches(data, start + prefix, HANDSHAKE) || data.getByte(start + prefix + HANDSHAKE.length) != 0
                || (anvil && data.getUnsignedShort(start + 10) != length - prefix)) return;

        if (!ForgeStream.compatible(channel) || channel.pipeline().get(ForgeStream.class) != null) return;
        byte[] marker = offered ? STREAM_ANSWER : STREAM_OFFER;
        if (outbound) {
            if (length + marker.length + 2 > 32767) return;
            data.writeBytes(marker).writeByte('A' + config.compressionWindowLog() - 10)
                    .writeByte('A' + config.maxPeerWindowLog() - 10);
            if (anvil) data.setShort(start + 10, data.readableBytes() - prefix);
        } else {
            int windows = data.writerIndex() - 2;
            if (windows - marker.length < start + prefix + HANDSHAKE.length
                    || !matches(data, windows - marker.length, marker)
                    || !compatibleWindows(data.getUnsignedByte(windows), data.getUnsignedByte(windows + 1))) return;
        }
        if (offered) {
            String after = channel.pipeline().get("decompress") == null ? "splitter" : "decompress";
            ForgeStream.start(channel, config, server, after);
        } else offered = true;
    }

    private boolean compatibleWindows(int send, int receive) {
        return send >= 'A' && send <= 'A' + config.maxPeerWindowLog() - 10
                && receive >= 'A' + config.compressionWindowLog() - 10 && receive <= 'R';
    }

    private static boolean matches(ByteBuf data, int offset, byte[] key) {
        for (int i = 0; i < key.length; ++i) if (data.getByte(offset + i) != key[i]) return false;
        return true;
    }
}
