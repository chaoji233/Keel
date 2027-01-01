package dev.keel.netty;

import dev.keel.core.config.ConfigMessage;
import dev.keel.core.config.ConfigOption;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ConfigCodecTest {
    @Test void longestListAndEntireSchemaRoundTrip() {
        Map<ConfigOption, String> all = new EnumMap<>(ConfigOption.class);
        for (ConfigOption option : ConfigOption.values()) all.put(option, option.fallback);
        all.put(ConfigOption.CHANNELS, String.join("", Collections.nCopies(ConfigOption.CHANNELS.max, "a")));
        ByteBuf data = Unpooled.buffer();
        try {
            ConfigCodec.write(data, new ConfigMessage(ConfigMessage.Action.OPEN, 4, all, all));
            assertTrue(data.readableBytes() < 32767);
            ConfigMessage copy = ConfigCodec.read(data);
            assertEquals(all, copy.values);
            assertEquals(all, copy.running);
            assertEquals(4, copy.revision);
            assertEquals(ConfigMessage.Action.OPEN, copy.action);
        } finally {
            data.release();
        }
    }

    @Test void recoveryHasOneRowAndPreservesLegacyWireIds() {
        ByteBuf data = Unpooled.buffer();
        try {
            Map<ConfigOption, String> settings = new EnumMap<>(ConfigOption.class);
            settings.put(ConfigOption.GRACE, "7");
            settings.put(ConfigOption.PROTOCOL, "tcp");
            ConfigCodec.write(data, new ConfigMessage(ConfigMessage.Action.OPEN, 1, settings, Collections.emptyMap()));
            assertEquals(2, data.getUnsignedByte(9));
            assertEquals(4, data.getUnsignedByte(10));
            assertEquals(28, data.getUnsignedByte(13));
            assertEquals(settings, ConfigCodec.read(data).values);

            data.clear().writeByte(ConfigMessage.Action.OPEN.ordinal()).writeLong(2).writeByte(2);
            data.writeByte(27).writeByte(1).writeByte('3').writeByte(4).writeByte(1).writeByte('9').writeByte(0);
            assertEquals(Collections.singletonMap(ConfigOption.GRACE, "3"), ConfigCodec.read(data).values);

            ConfigMessage edit = new ConfigMessage(ConfigMessage.Action.EDIT, 2,
                    Collections.singletonMap(ConfigOption.GRACE, "0"), Collections.emptyMap());
            ConfigCodec.write(data.clear(), edit);
            assertEquals(4, data.getUnsignedByte(10));
            assertEquals(27, data.getUnsignedByte(13));
            assertEquals(edit.values, ConfigCodec.read(data).values);

            data.clear().writeByte(ConfigMessage.Action.EDIT.ordinal()).writeLong(2).writeByte(2);
            data.writeByte(27).writeByte(1).writeByte('0').writeByte(27).writeByte(1).writeByte('7').writeByte(0);
            assertThrows(DecoderException.class, () -> ConfigCodec.read(data));
        } finally {
            data.release();
        }
    }

    @Test void invalidIndexesAndTrailingDataAreRejected() {
        ByteBuf data = Unpooled.buffer();
        try {
            data.writeByte(255);
            assertThrows(DecoderException.class, () -> ConfigCodec.read(data));
            data.clear().writeByte(1).writeLong(0).writeByte(1).writeByte(255);
            assertThrows(DecoderException.class, () -> ConfigCodec.read(data));
            data.clear().writeByte(1).writeLong(0).writeByte(0).writeByte(0).writeByte(1);
            assertThrows(DecoderException.class, () -> ConfigCodec.read(data));
        } finally {
            data.release();
        }
    }
}
