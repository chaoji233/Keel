package dev.keel.core.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static dev.keel.core.config.ConfigMessage.Action.*;
import static dev.keel.core.config.ConfigOption.*;
import static dev.keel.core.config.ConfigOption.Side.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigEditorTest {
    @TempDir Path directory;
    private final AtomicInteger recordings = new AtomicInteger();

    private ConfigService service(String name) throws IOException {
        return new ConfigService(new ConfigStore(directory.resolve(name)), edits -> recordings.incrementAndGet());
    }

    private ConfigEditor open(ConfigService local, boolean integrated, ConfigMessage remote) {
        return new ConfigEditor(local, (key, args) -> key.endsWith(PORT.key) ? "端口" : key, integrated, remote);
    }

    @Test void hostGuestsAndOperatorsSeeOnlyTheirOwnSettings() throws IOException {
        ConfigService local = service("client"), server = service("server");
        ConfigEditor guest = open(local, false, server.open(0));
        assertFalse(guest.tabs());
        assertFalse(guest.select(SERVER));
        assertFalse(guest.select(BOTH));
        assertEquals(19, guest.matches().size());
        assertFalse(guest.matches().contains(QUIC));
        assertFalse(guest.matches().contains(TCP));
        assertEquals(java.util.Arrays.asList("auto", "tcp", "quic"), guest.choices(PROTOCOL));
        assertFalse(server.open(4).values.containsKey(PROTOCOL));
        assertTrue(server.open(1).values.isEmpty());
        assertFalse(server.open(2).values.containsKey(TRACE));
        assertFalse(server.open(3).values.containsKey(TRACE_LIMIT));
        assertEquals(24, server.open(4).values.size());
        ConfigEditor host = open(local, true, server.open(4));
        assertFalse(host.tabs());
        assertEquals(BOTH, host.scope());
        assertEquals(ConfigOption.values().length, host.matches().size());
        assertEquals(CLIENT, open(local, false, null).scope());
    }

    @Test void sharedControllerHasOneStableRowEvenWithQuicOff() throws IOException {
        ConfigEditor editor = open(service("client"), false, null);
        assertEquals(3, CONGESTION.ordinal());
        assertEquals("bbr", editor.value(CONGESTION));
        assertEquals(java.util.Arrays.asList(PROTOCOL, CONGESTION), editor.matches().subList(0, 2));
        assertTrue(editor.detail(PORT).contains("game_port"));
        editor.edit(PROTOCOL, "tcp");
        assertTrue(editor.detail(PORT).contains("requires_quic"));
        assertTrue(editor.detail(GRACE).contains("QUIC + Keel TCP"));
        assertTrue(editor.timing(GRACE).endsWith(".connect"));
        for (String query : new String[]{"BBR", "cubic", "NewReno", "quic.congestion", "network.congestion"}) {
            editor.filter("network", query);
            assertEquals(Collections.singletonList(CONGESTION), editor.matches());
        }
        assertTrue(editor.detail(CONGESTION).contains("QUIC + TCP"));
        editor.edit(CONGESTION, "cubic");
        editor.reset();
        assertEquals("bbr", editor.value(CONGESTION));
        assertEquals("tcp", editor.value(PROTOCOL));
        assertTrue(editor.detail(WINDOW).contains("4 MiB"));
    }

    @Test void liveEditsKeepTheirScopeAndProtocolPausesCanBeReversed() throws IOException {
        ConfigService local = service("client");
        ConfigStore store = new ConfigStore(directory.resolve("server"));
        AtomicReference<java.util.Set<ConfigOption>> changed = new AtomicReference<>();
        ConfigService server = new ConfigService(store, changed::set);
        ConfigEditor editor = open(local, false, server.open(2));
        assertTrue(editor.detail(BATCH).contains("Keel TCP"));
        assertTrue(editor.timing(BATCH).endsWith(".live"));
        assertTrue(editor.timing(QUIC).endsWith(".live"));
        editor.edit(BATCH, "false");
        editor.edit(QUIC, "false");
        editor.edit(TCP, "false");
        editor.submit(request -> editor.receive(server.receive(request, 2)));
        assertTrue(editor.status().endsWith(".saved"));
        assertTrue(changed.get().contains(BATCH));
        assertFalse(store.server().batchSmallWrites());
        assertFalse(store.server().quicEnabled());
        assertFalse(store.server().tcpEnabled());
        editor.edit(QUIC, "true");
        editor.edit(TCP, "true");
        editor.submit(request -> editor.receive(server.receive(request, 2)));
        assertTrue(store.server().quicEnabled());
        assertTrue(store.server().tcpEnabled());
        assertTrue(editor.select(CLIENT));
        assertTrue(editor.timing(TRACE).endsWith(".live"));
        assertTrue(editor.timing(TRACE_LIMIT).endsWith(".live"));
        editor.edit(TRACE, "true");
        editor.submit(request -> fail("Client recording belongs to this machine"));
        assertTrue(editor.status().endsWith(".saved"));
        assertEquals(1, recordings.get());
        assertFalse(store.server().traceEnabled());
    }

    @Test void enablingAnUninitializedProtocolRemainsPendingUntilRestart() throws IOException {
        Path file = directory.resolve("server");
        java.nio.file.Files.write(file, java.util.Arrays.asList("quic.enabled=false", "tcp.enabled=false"));
        ConfigStore store = new ConfigStore(file);
        ConfigService service = new ConfigService(store, edits -> {});
        ConfigEditor host = open(service, true, null);
        host.edit(QUIC, "true");
        host.edit(TCP, "true");
        host.submit(request -> fail());
        assertTrue(host.pending(QUIC));
        assertTrue(host.pending(TCP));
        assertFalse(store.server().quicEnabled());
        assertFalse(store.server().tcpEnabled());
        ConfigStore restarted = new ConfigStore(file);
        assertTrue(restarted.server().quicEnabled());
        assertTrue(restarted.server().tcpEnabled());
    }

    @Test void clientProtocolMigratesWithoutChangingTheLanListener() throws IOException {
        Path file = directory.resolve("migrate.properties");
        java.nio.file.Files.write(file, java.util.Arrays.asList("quic.enabled=false", "tcp.enabled=true"));
        ConfigStore store = new ConfigStore(file);
        ConfigService service = new ConfigService(store, edits -> fail("No recording changes"));
        ConfigEditor editor = open(service, false, null);
        assertEquals("tcp", editor.value(PROTOCOL));
        assertTrue(store.saved().clientTcpEnabled());
        assertFalse(store.saved().clientQuicEnabled());
        editor.edit(PROTOCOL, "quic");
        editor.submit(unexpected -> fail("Local settings must stay local"));
        KeelConfig saved = KeelConfig.load(file);
        assertTrue(saved.clientQuicEnabled());
        assertFalse(saved.clientTcpEnabled());
        assertFalse(saved.automaticProtocol());
        assertFalse(store.server().quicEnabled());
        assertFalse(saved.quicEnabled());
        assertTrue(saved.tcpEnabled());
        assertThrows(SecurityException.class, () -> store.save(store.revision(), SERVER, true,
                Collections.singletonMap(PROTOCOL, "auto")));
        assertThrows(IllegalArgumentException.class, () -> PROTOCOL.validate("unknown"));
        java.nio.file.Files.write(file, java.util.Arrays.asList("quic.enabled=false", "tcp.enabled=false"));
        ConfigEditor vanilla = open(service("migrate.properties"), false, null);
        assertEquals("vanilla", vanilla.value(PROTOCOL));
        assertTrue(vanilla.choices(PROTOCOL).contains("vanilla"));
    }

    @Test void recoveryHasOneRowAndUsesTheListenerSnapshot() throws IOException {
        ConfigStore store = new ConfigStore(directory.resolve("server"));
        ConfigService server = new ConfigService(store, edits -> fail("Unexpected trace change"));
        ConfigEditor editor = open(service("client"), false, server.open(4));
        assertEquals(26, TRACE_LIMIT.ordinal());
        assertEquals(4, GRACE.ordinal());
        assertTrue(editor.matches().indexOf(GRACE) < editor.matches().indexOf(LEVEL));
        for (String term : new String[]{"tcp.resumeGraceSeconds", "quic.resumeGraceSeconds", "resumeGraceSeconds"}) {
            editor.filter("network", term);
            assertEquals(Collections.singletonList(GRACE), editor.matches());
        }
        editor.edit(GRACE, "16");
        assertFalse(editor.canSave());
        editor.edit(GRACE, "0");
        assertTrue(editor.detail(GRACE).contains("off"));
        editor.submit(message -> editor.receive(server.receive(message, 4)));
        assertEquals(0, store.saved().resumeGraceSeconds());
        assertEquals(15, store.server().resumeGraceSeconds());
        assertTrue(editor.pending(GRACE));
        assertEquals(0, KeelConfig.load(directory.resolve("server")).resumeGraceSeconds());
    }

    @Test void filtersAndResetKeepHiddenEditsAndValidateTheWholeDraft() throws IOException {
        ConfigService local = service("client");
        ConfigEditor editor = open(local, false, null);
        editor.edit(PORT, "65536");
        editor.edit(LEVEL, "4");
        editor.filter("compression", "COMPRESSION.level");
        assertEquals(Collections.singletonList(LEVEL), editor.matches());
        assertFalse(editor.canSave());
        editor.reset();
        assertEquals(LEVEL.fallback, editor.value(LEVEL));
        assertTrue(editor.invalid(PORT));
        editor.filter("all", "端口");
        assertEquals(Collections.singletonList(PORT), editor.matches());
        editor.edit(PORT, "25567");
        assertTrue(editor.canSave());
        editor.submit(unexpected -> fail("Local edits must not be sent"));
        assertFalse(editor.dirty());
        assertEquals("25567", open(local, false, null).value(PORT));
        assertFalse(editor.pending(PORT));
    }

    @Test void serverSavesRecheckAccessAndNeverApplyRemoteValuesLocally() throws IOException {
        ConfigService local = service("client"), server = service("server");
        ConfigEditor editor = open(local, false, server.open(4));
        AtomicReference<ConfigMessage> sent = new AtomicReference<>();
        editor.edit(TRACE, "true");
        editor.edit(PORT, "25566");
        assertFalse(editor.select(CLIENT));
        editor.submit(sent::set);
        assertTrue(editor.busy());
        assertFalse(editor.select(CLIENT));
        assertFalse(editor.receive(server.open(4)));
        assertEquals(DENIED, server.receive(sent.get(), 0).action);
        assertEquals(DENIED, server.receive(sent.get(), 2).action);
        assertTrue(editor.receive(server.receive(sent.get(), 2)));
        assertTrue(editor.canSave());
        assertEquals(0, recordings.get());
        editor.submit(sent::set);
        ConfigMessage response = server.receive(sent.get(), 4);
        assertEquals(SAVED, response.action);
        assertTrue(editor.receive(response));
        assertEquals(STALE, server.receive(sent.get(), 4).action);
        assertEquals(1, recordings.get());
        assertEquals("25566", editor.value(PORT));
        assertEquals(PORT.fallback, editor.running(PORT));
        assertTrue(editor.select(CLIENT));
        assertEquals(PORT.fallback, editor.value(PORT));
        assertFalse(editor.receive(response));
        assertTrue(editor.select(SERVER));
        assertEquals("25566", editor.value(PORT));
    }

    @Test void untrustedPeerCannotSupplyInvalidSliderValuesOrChangeLocalScope() throws IOException {
        ConfigService local = service("client");
        ConfigMessage bad = new ConfigMessage(OPEN, 1, Collections.singletonMap(LEVEL, "bogus"), Collections.emptyMap());
        ConfigMessage wrongSide = new ConfigMessage(OPEN, 1, Collections.singletonMap(DELAY, "10"), Collections.emptyMap());
        assertEquals(CLIENT, open(local, false, bad).scope());
        assertFalse(open(local, false, wrongSide).tabs());
        ConfigEditor editor = open(local, false, service("server").open(4));
        editor.edit(LEVEL, "2");
        editor.submit(request -> assertEquals(EDIT, request.action));
        assertTrue(editor.receive(new ConfigMessage(SAVED, 1, bad.values, bad.running)));
        assertTrue(editor.canSave());
        assertEquals("2", editor.value(LEVEL));
        assertEquals(LEVEL.fallback, open(local, false, null).value(LEVEL));
    }

    @Test void timeoutDoesNotDiscardDraftOrAcceptLateReplies() throws IOException {
        ConfigService server = service("server");
        ConfigEditor editor = open(service("client"), false, server.open(2));
        editor.edit(PRIORITIZE, "false");
        editor.submit(request -> assertEquals(EDIT, request.action));
        for (int i = 0; i < 119; i++) assertFalse(editor.tick());
        assertTrue(editor.tick());
        assertFalse(editor.receive(ConfigMessage.empty(SAVED)));
        assertTrue(editor.canSave());
        assertEquals("false", editor.value(PRIORITIZE));
    }
}
