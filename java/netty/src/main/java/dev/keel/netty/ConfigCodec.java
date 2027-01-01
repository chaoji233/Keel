package dev.keel.netty;

import dev.keel.core.config.ConfigMessage;
import dev.keel.core.config.ConfigMessage.Action;
import dev.keel.core.config.ConfigOption;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;

/** Minecraft VarInts and UTF-8 strings, shared across both generations of Netty. */
public final class ConfigCodec {
    public static final String CHANNEL = "keel:config_v1";
    // ID 4 now covers both transports. Keep the old TCP slot out of the option list.
    private static final int LEGACY_TCP_GRACE = 27;
    private static final ConfigOption[] OPTIONS = ConfigOption.values();
    private static final Action[] ACTIONS = Action.values();

    private ConfigCodec() {}

    public static ConfigMessage read(ByteBuf in) {
        int action = index(in, ACTIONS.length);
        ConfigMessage result = new ConfigMessage(ACTIONS[action], in.readLong(), readMap(in), readMap(in));
        if (in.isReadable()) throw new DecoderException("Trailing configuration data");
        return result;
    }

    private static int index(ByteBuf in, int limit) {
        int id = in.readUnsignedByte();
        if (id >= limit) throw new DecoderException("Invalid configuration index");
        return id;
    }

    private static Map<ConfigOption, String> readMap(ByteBuf in) {
        int count = index(in, OPTIONS.length + 2);
        Map<ConfigOption, String> result = new EnumMap<>(ConfigOption.class);
        String tcpGrace = null;
        for (int i = 0; i < count; i++) {
            int id = index(in, OPTIONS.length + 1);
            ConfigOption key = id == LEGACY_TCP_GRACE ? ConfigOption.GRACE
                    : OPTIONS[id > LEGACY_TCP_GRACE ? id - 1 : id];
            int size = in.readUnsignedByte();
            if (size >= 128) size = (size & 127) | (index(in, 128) << 7);
            // All valid config_v1 values are ASCII. The longest list is 8191 bytes.
            if (size > (key == ConfigOption.CHANNELS ? key.max : 32) || size > in.readableBytes()) {
                throw new DecoderException("Invalid configuration length");
            }
            String value = in.toString(in.readerIndex(), size, StandardCharsets.UTF_8);
            in.skipBytes(size);
            if (id == LEGACY_TCP_GRACE) {
                if (tcpGrace != null) throw new DecoderException("Duplicate Keel option");
                tcpGrace = value;
            } else if (result.put(key, value) != null) throw new DecoderException("Duplicate Keel option");
        }
        if (tcpGrace != null) {
            String quicGrace = result.get(ConfigOption.GRACE);
            try {
                int seconds = Integer.parseInt(ConfigOption.GRACE.validate(tcpGrace));
                if (quicGrace != null) seconds = Math.min(seconds, Integer.parseInt(ConfigOption.GRACE.validate(quicGrace)));
                result.put(ConfigOption.GRACE, Integer.toString(seconds));
            } catch (IllegalArgumentException invalid) {
                throw new DecoderException("Invalid recovery time", invalid);
            }
        }
        return result;
    }

    public static void write(ByteBuf out, ConfigMessage message) {
        out.writeByte(message.action.ordinal()).writeLong(message.revision);
        writeMap(out, message.values, message.action == Action.EDIT);
        writeMap(out, message.running, false);
    }

    private static void writeMap(ByteBuf out, Map<ConfigOption, String> map, boolean edit) {
        // Mirror an edit for older servers that still store the two deadlines separately.
        boolean mirror = edit && map.containsKey(ConfigOption.GRACE);
        out.writeByte(map.size() + (mirror ? 1 : 0));
        map.forEach((key, value) -> {
            int id = key.ordinal();
            writeEntry(out, id >= LEGACY_TCP_GRACE ? id + 1 : id, value);
        });
        if (mirror) writeEntry(out, LEGACY_TCP_GRACE, map.get(ConfigOption.GRACE));
    }

    private static void writeEntry(ByteBuf out, int id, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeByte(id);
        if (bytes.length >= 128) out.writeByte(bytes.length | 128).writeByte(bytes.length >>> 7);
        else out.writeByte(bytes.length);
        out.writeBytes(bytes);
    }
}
