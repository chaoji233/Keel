package dev.keel.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeelConfigTest {
    @Test void missingSettingsUseDefaultsAndExplicitSettingsSurvive(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        KeelConfig defaults = KeelConfig.load(file);
        assertEquals(3, defaults.compressionLevel());
        assertEquals(22, defaults.compressionWindowLog());
        assertTrue(defaults.chunkCacheEnabled() && defaults.playCompression());
        Files.write(file, java.util.Arrays.asList("compression.level=6", "chunkCache.enabled=false"));
        KeelConfig partial = KeelConfig.load(file);
        assertEquals(6, partial.compressionLevel());
        assertEquals(22, partial.compressionWindowLog());
        assertFalse(partial.chunkCacheEnabled());
        Files.write(file, java.util.Arrays.asList("compression.level=6", "compression.windowLog=20"));
        KeelConfig preserved = KeelConfig.load(file);
        assertEquals(6, preserved.compressionLevel());
        assertEquals(20, preserved.compressionWindowLog());
    }

    @Test void trimsSettingsWithoutEnablingMalformedFlags(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        Files.write(file, java.util.Arrays.asList("quic.enabled=TrUe  ", "tcp.enabled=FALSE\t",
                "quic.congestion=cubic ", "quic.batchSmallWrites=true ",
                "compression.adaptive=TRUE ", "trace.enabled=1", "chunkCache.persistent=no"));
        KeelConfig settings = KeelConfig.load(file);
        assertTrue(settings.quicEnabled());
        assertFalse(settings.tcpEnabled());
        assertEquals("cubic", settings.congestion());
        assertTrue(settings.batchSmallWrites());
        assertTrue(settings.adaptiveCompression());
        assertFalse(settings.traceEnabled());
        assertFalse(settings.persistentChunks());
    }

    @Test void publicChannelsAreExplicitAndNewTransformsRespectMasterSwitches(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        KeelConfig defaults = KeelConfig.load(file);
        assertTrue(defaults.publicChannels().isEmpty());
        assertTrue(defaults.regionalOffers());
        Files.write(file, java.util.Arrays.asList("payloadCache.channels=example:tags, *, invalid, example:tags, a:b/c",
                "compression.play=false", "chunkCache.enabled=false"));
        KeelConfig settings = KeelConfig.load(file);
        assertEquals(2, settings.publicChannels().size());
        assertTrue(settings.publicChannels().contains("a:b/c"));
        assertFalse(settings.regionalOffers());
        assertFalse(settings.playCompression());
    }

    @Test void legacyPublicChannelsKeepCaseAndHonorExplicitOptOuts(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        Files.write(file, java.util.Arrays.asList("payloadCache.channels=legacy:Public|Tags,legacy:*,legacy:Bad Name,legacy:Public|Tags",
                "compression.play=false", "chunkCache.enabled=false"));
        KeelConfig settings = KeelConfig.load(file);
        assertEquals(java.util.Collections.singleton("legacy:Public|Tags"), settings.publicChannels());
        assertFalse(settings.playCompression());
        assertFalse(settings.persistentChunks());
        assertFalse(settings.regionalOffers());
    }

    @Test
    void terrainPoliciesAreBoundedAndRespectTheirParentSwitches(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        KeelConfig defaults = KeelConfig.load(file);
        assertTrue(defaults.heightmaps() && defaults.flightDeferral() && defaults.interactionAware());
        assertTrue(defaults.chunkRetention());
        assertFalse(defaults.adaptiveCompression());
        Files.write(file, java.util.Arrays.asList("chunks.prioritize=false", "chunkCache.enabled=false",
                "compression.adaptive=true",
                "chunks.interactionHoldMillis=-1", "chunks.targetQueueMillis=999"));
        KeelConfig disabled = KeelConfig.load(file);
        assertFalse(disabled.flightDeferral() || disabled.interactionAware() || disabled.heightmaps());
        assertFalse(disabled.adaptiveCompression());
        assertFalse(disabled.chunkRetention());
        assertEquals(500, disabled.interactionHoldMillis());
        assertEquals(40, disabled.targetQueueMillis());
    }

    @Test
    void newAndMissingSettingsUseBbrAndExplicitChoicesSurvive(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        assertEquals("bbr", KeelConfig.load(file).congestion());
        assertTrue(Files.readAllLines(file).contains("network.congestion=bbr"));
        Files.write(file, new byte[0]);
        assertEquals("bbr", KeelConfig.load(file).congestion());
        for (String name : new String[]{"cubic", "BBR", "newreno"}) {
            String line = "quic.congestion=" + name;
            Files.write(file, line.getBytes(StandardCharsets.UTF_8));
            assertEquals(name, KeelConfig.load(file).congestion());
            assertEquals(line, Files.readAllLines(file).get(0));
        }
    }

    @Test
    void serverSmallWriteBatchingCanBeDisabled(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        assertTrue(KeelConfig.load(file).batchSmallWrites());
        assertTrue(Files.readAllLines(file).contains("network.batchSmallWrites=true"));
        Files.write(file, java.util.Collections.singletonList("quic.batchSmallWrites=false"));
        assertFalse(KeelConfig.load(file).batchSmallWrites());
        Files.write(file, java.util.Arrays.asList("quic.batchSmallWrites=true", "network.batchSmallWrites=false"));
        assertFalse(KeelConfig.load(file).batchSmallWrites());
    }

    @Test
    void schedulerAndNativeEndpointsUseTheSameControllerCodes() {
        assertEquals(0, CongestionControl.fromName("Cubic").nativeCode());
        assertEquals(1, CongestionControl.fromName("bbr").nativeCode());
        assertEquals(2, CongestionControl.fromName("newreno").nativeCode());
        assertEquals(CongestionControl.BBR, CongestionControl.fromName(null));
        assertEquals(CongestionControl.BBR, CongestionControl.fromName("unknown"));
    }

    @Test
    void boundsRecoveryAndPreservesExistingFiles(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("keel.properties");
        assertEquals(15, KeelConfig.load(file).resumeGraceSeconds());
        for (String value : new String[]{"0", "7", "15", "16", "-1", "bad"}) {
            String line = "network.resumeGraceSeconds=" + value;
            Files.write(file, line.getBytes(StandardCharsets.UTF_8));
            int expected = value.equals("0") ? 0 : value.equals("7") ? 7 : 15;
            assertEquals(expected, KeelConfig.load(file).resumeGraceSeconds());
            assertEquals(line, Files.readAllLines(file).get(0));
        }
    }
}
