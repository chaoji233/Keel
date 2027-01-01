package dev.keel.core.config;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.ConcurrentModificationException;
import java.util.EnumMap;
import java.util.Map;
import java.util.Properties;

/** Local clients and integrated servers share a file, but bound listeners keep their startup settings. */
public final class ConfigStore {
    private final Path file;
    private final KeelConfig startup;
    private byte[] disk;
    private long revision;
    private volatile KeelConfig saved;
    private volatile KeelConfig server;

    public ConfigStore(Path file) throws IOException {
        this.file = file;
        startup = server = saved = KeelConfig.load(file);
        disk = Files.readAllBytes(file);
    }

    public KeelConfig saved() { return saved; }
    /** Listener resources must survive a temporary admission pause, including on LAN. */
    public KeelConfig startup() { return startup; }
    public KeelConfig server() { return server; }
    public synchronized long revision() { return revision; }

    public synchronized void save(long expected, ConfigOption.Side scope, boolean owner,
                                  Map<ConfigOption, String> edits) throws IOException {
        if (expected != revision) throw new ConcurrentModificationException();
        if (edits.isEmpty()) throw new IllegalArgumentException("Empty edit");
        Map<ConfigOption, String> active = new EnumMap<>(ConfigOption.class);
        for (Map.Entry<ConfigOption, String> entry : edits.entrySet()) {
            ConfigOption option = entry.getKey();
            if (!option.allowed(scope, owner)) throw new SecurityException(option.key);
            if (option.serverApply == ConfigOption.Apply.RESTART) continue;
            if (option == ConfigOption.QUIC && !startup.quicEnabled()) continue;
            if (option == ConfigOption.TCP && !startup.tcpEnabled()) continue;
            active.put(option, entry.getValue());
        }
        KeelConfig next = saved.with(edits);
        KeelConfig runtime = server.with(active);
        Properties properties = new Properties();
        properties.load(new ByteArrayInputStream(disk));
        KeelConfig.migrate(properties);
        edits.keySet().forEach(option -> properties.setProperty(option.key, next.value(option)));
        Path temp = Files.createTempFile(file.getParent(), "keel-", ".tmp");
        try {
            try (OutputStream output = Files.newOutputStream(temp)) {
                properties.store(output, "Keel configuration");
            }
            byte[] contents = Files.readAllBytes(temp);
            if (!Arrays.equals(disk, Files.readAllBytes(file))) throw new ConcurrentModificationException();
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            disk = contents;
            saved = next;
            server = runtime;
            revision++;
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
