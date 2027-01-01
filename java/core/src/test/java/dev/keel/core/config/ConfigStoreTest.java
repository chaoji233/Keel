package dev.keel.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;

import static dev.keel.core.config.ConfigOption.*;
import static dev.keel.core.config.ConfigOption.Side.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigStoreTest {
    @TempDir Path directory;

    @Test void migrateLegacyControllerOnSaveAndPreferTheSharedKey() throws Exception {
        Path file = directory.resolve("keel.properties");
        for (boolean both : new boolean[]{false, true}) {
            Files.write(file, Arrays.asList("quic.congestion=cubic", "mod.other=keep",
                    both ? "network.congestion=newreno" : ""));
            ConfigStore store = new ConfigStore(file);
            String expected = both ? "newreno" : "cubic";
            assertEquals(expected, store.saved().congestion());
            store.save(0, CLIENT, false, Collections.singletonMap(PORT, "25566"));
            assertTrue(Files.readAllLines(file).contains("network.congestion=" + expected));
            assertTrue(Files.readAllLines(file).contains("mod.other=keep"));
            assertFalse(Files.readAllLines(file).stream().anyMatch(s -> s.startsWith("quic.congestion=")));
            store.save(1, CLIENT, false, Collections.singletonMap(CONGESTION, "BBR"));
            assertEquals("bbr", KeelConfig.load(file).congestion());
            assertEquals(expected, store.server().congestion());
        }
    }

    @Test void recoveryMigratesBothLegacyKeysWithoutExtendingEitherLimit() throws Exception {
        Path file = directory.resolve("settings.properties");
        for (String[] sample : new String[][] {
                {"7", "quic.resumeGraceSeconds=7"},
                {"9", "tcp.resumeGraceSeconds=9"},
                {"0", "quic.resumeGraceSeconds=15", "tcp.resumeGraceSeconds=0"},
                {"3", "quic.resumeGraceSeconds=3", "tcp.resumeGraceSeconds=12"},
                {"8", "quic.resumeGraceSeconds=invalid", "tcp.resumeGraceSeconds=8"},
                {"11", "quic.resumeGraceSeconds=0", "tcp.resumeGraceSeconds=2", "network.resumeGraceSeconds=11"}
        }) {
            Files.write(file, Arrays.asList(sample).subList(1, sample.length));
            ConfigStore store = new ConfigStore(file);
            assertEquals(Integer.parseInt(sample[0]), store.server().resumeGraceSeconds());
            store.save(0, CLIENT, true, Collections.singletonMap(LEVEL, "5"));
            Properties saved = new Properties();
            try (java.io.InputStream in = Files.newInputStream(file)) { saved.load(in); }
            assertEquals(sample[0], saved.getProperty("network.resumeGraceSeconds"));
            assertFalse(saved.containsKey("quic.resumeGraceSeconds"));
            assertFalse(saved.containsKey("tcp.resumeGraceSeconds"));
            assertEquals(store.server().resumeGraceSeconds(), KeelConfig.load(file).resumeGraceSeconds());
        }
    }

    @Test void allOptionsRoundTripWithBoundsAndExplicitScopes() throws Exception {
        Path file = directory.resolve("keel.properties");
        ConfigStore store = new ConfigStore(file);
        Properties properties = new Properties();
        try (java.io.InputStream in = Files.newInputStream(file)) { properties.load(in); }
        assertEquals(28, properties.size());
        assertEquals(properties.size(), ConfigOption.values().length);
        Map<ConfigOption, String> edits = new EnumMap<>(ConfigOption.class);
        for (ConfigOption option : ConfigOption.values()) {
            assertEquals(option.fallback, properties.getProperty(option.key));
            assertEquals(option.fallback, option.validate(option.fallback));
            assertTrue(option.allowed(CLIENT, true) || option.allowed(SERVER, true));
            switch (option.kind) {
                case INTEGER:
                    assertThrows(IllegalArgumentException.class, () -> option.validate("" + (option.min - 1)));
                    assertThrows(IllegalArgumentException.class, () -> option.validate("" + (option.max + 1)));
                    edits.put(option, "" + (option.min == Integer.parseInt(option.fallback) ? option.max : option.min));
                    break;
                case FLAG: edits.put(option, "" + !Boolean.parseBoolean(option.fallback)); break;
                case CONTROLLER: edits.put(option, "cubic"); break;
                case PROTOCOL: edits.put(option, "tcp"); break;
                case LIST: edits.put(option, "mod:recipes,mod:tags"); break;
            }
        }
        store.save(0, BOTH, true, edits);
        KeelConfig reloaded = KeelConfig.load(file);
        for (ConfigOption option : ConfigOption.values()) {
            assertEquals(edits.get(option), reloaded.value(option), option.key);
            assertEquals(edits.get(option), store.saved().value(option));
            assertEquals(option.serverApply == Apply.RESTART ? option.fallback : edits.get(option),
                    store.server().value(option), option.key);
        }
        assertFalse(store.server().prioritizeChunks());
        assertFalse(store.server().quicEnabled());
        assertTrue(store.startup().quicEnabled());
        assertFalse(reloaded.quicEnabled());
        assertEquals(1, store.revision());
    }

    @Test void aRejectedBatchCannotPartiallyApplyOrOverwriteANewerEdit() throws Exception {
        Path file = directory.resolve("keel.properties");
        Files.write(file, Arrays.asList("future.option=yes", "chunks.prioritize=false"));
        ConfigStore store = new ConfigStore(file);
        byte[] before = Files.readAllBytes(file);
        assertRejectedEdits(store);
        assertArrayEquals(before, Files.readAllBytes(file));
        assertEquals(0, store.revision());
        assertFalse(store.server().prioritizeChunks());
        store.save(0, SERVER, false, Collections.singletonMap(PRIORITIZE, "true"));
        assertTrue(store.server().flightDeferral());
        assertTrue(Files.readAllLines(file).contains("future.option=yes"));
        assertThrows(ConcurrentModificationException.class,
                () -> store.save(0, SERVER, true, Collections.singletonMap(TRACE, "true")));
        Files.write(file, Collections.singletonList("quic.port=25566"));
        assertThrows(ConcurrentModificationException.class,
                () -> store.save(1, SERVER, true, Collections.singletonMap(TRACE, "true")));
        assertEquals(25566, KeelConfig.load(file).quicPort());
        assertFalse(store.server().traceEnabled());
    }

    private static void assertRejectedEdits(ConfigStore store) {
        Map<ConfigOption, String> edits = new EnumMap<>(ConfigOption.class);
        edits.put(PRIORITIZE, "true");
        edits.put(TRACE, "true");
        assertThrows(SecurityException.class, () -> store.save(0, SERVER, false, edits));
        assertThrows(SecurityException.class, () -> store.save(0, CLIENT, true, edits));
        assertThrows(SecurityException.class, () -> store.save(0, SERVER, true, Collections.singletonMap(DELAY, "50")));
        edits.put(LEVEL, "20");
        assertThrows(IllegalArgumentException.class, () -> store.save(0, SERVER, true, edits));
        assertThrows(IllegalArgumentException.class, () -> CHANNELS.validate("mod:ok,*"));
        String[] channels = new String[65];
        Arrays.setAll(channels, i -> "m:t" + i);
        assertThrows(IllegalArgumentException.class, () -> CHANNELS.validate(String.join(",", channels)));
        assertThrows(IllegalArgumentException.class, () -> CONGESTION.validate("unknown"));
        assertThrows(IllegalArgumentException.class, () -> QUIC.validate("1"));
    }
}
