package dev.keel.core.config;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Immutable user configuration, stored as {@code config/keel.properties}.
 *
 * <p>A properties file keeps the loader-independent code free of JSON/TOML libraries,
 * which differ between Minecraft versions.
 */
public final class KeelConfig {
    /** Configuration with every option at its default value. */
    public static final KeelConfig DEFAULTS = new KeelConfig(new Properties());

    private final boolean quicEnabled;
    private final boolean tcpEnabled;
    private final int quicPort;
    private final String congestion;
    private final int resumeGraceSeconds;
    private final boolean batchSmallWrites;
    private final int quicTimeoutMillis;
    private final int tcpDelayMillis;
    private final boolean chunkCacheEnabled;
    private final boolean persistentChunks;
    private final boolean chunkDeltas;
    private final boolean prioritizeChunks;
    private final boolean flightDeferral;
    private final boolean interactionAware;
    private final int interactionHoldMillis;
    private final int targetQueueMillis;
    private final boolean heightmaps;
    private final boolean chunkRetention;
    private final boolean adaptiveCompression;
    private final boolean playCompression;
    private final boolean regionalOffers;
    private final Set<String> publicChannels;
    private final int compressionLevel;
    private final int compressionWindowLog;
    private final int maxPeerWindowLog;
    private final boolean traceEnabled;
    private final int traceMaxMegabytes;

    private final Map<ConfigOption, String> values = new EnumMap<>(ConfigOption.class);

    private KeelConfig(Properties properties) {
        migrate(properties);
        for (ConfigOption option : ConfigOption.values()) {
            values.put(option, option.read(properties.getProperty(option.key)));
        }
        quicEnabled = Boolean.parseBoolean(value(ConfigOption.QUIC));
        tcpEnabled = Boolean.parseBoolean(value(ConfigOption.TCP));
        quicPort = Integer.parseInt(value(ConfigOption.PORT));
        congestion = value(ConfigOption.CONGESTION);
        resumeGraceSeconds = Integer.parseInt(value(ConfigOption.GRACE));
        batchSmallWrites = Boolean.parseBoolean(value(ConfigOption.BATCH));
        quicTimeoutMillis = Integer.parseInt(value(ConfigOption.TIMEOUT));
        tcpDelayMillis = Integer.parseInt(value(ConfigOption.DELAY));
        chunkCacheEnabled = Boolean.parseBoolean(value(ConfigOption.CACHE));
        chunkDeltas = Boolean.parseBoolean(value(ConfigOption.DELTA));
        persistentChunks = Boolean.parseBoolean(value(ConfigOption.PERSISTENT));
        prioritizeChunks = Boolean.parseBoolean(value(ConfigOption.PRIORITIZE));
        flightDeferral = Boolean.parseBoolean(value(ConfigOption.FLIGHT));
        interactionAware = Boolean.parseBoolean(value(ConfigOption.INTERACTION));
        interactionHoldMillis = Integer.parseInt(value(ConfigOption.HOLD));
        targetQueueMillis = Integer.parseInt(value(ConfigOption.QUEUE));
        heightmaps = Boolean.parseBoolean(value(ConfigOption.HEIGHTMAPS));
        chunkRetention = Boolean.parseBoolean(value(ConfigOption.RETENTION));
        adaptiveCompression = Boolean.parseBoolean(value(ConfigOption.ADAPTIVE));
        playCompression = Boolean.parseBoolean(value(ConfigOption.PLAY));
        regionalOffers = Boolean.parseBoolean(value(ConfigOption.REGIONAL));
        compressionLevel = Integer.parseInt(value(ConfigOption.LEVEL));
        compressionWindowLog = Integer.parseInt(value(ConfigOption.WINDOW));
        maxPeerWindowLog = Integer.parseInt(value(ConfigOption.PEER_WINDOW));
        traceEnabled = Boolean.parseBoolean(value(ConfigOption.TRACE));
        traceMaxMegabytes = Integer.parseInt(value(ConfigOption.TRACE_LIMIT));
        Set<String> channels = new LinkedHashSet<>();
        String list = value(ConfigOption.CHANNELS);
        if (!list.isEmpty()) Collections.addAll(channels, list.split(","));
        publicChannels = Collections.unmodifiableSet(channels);
    }

    // Only persist the migration on a normal save. An explicit shared choice takes precedence.
    static void migrate(Properties properties) {
        if (!properties.containsKey(ConfigOption.PROTOCOL.key)) {
            boolean udp = Boolean.parseBoolean(ConfigOption.QUIC.read(properties.getProperty(ConfigOption.QUIC.key)));
            boolean tcp = Boolean.parseBoolean(ConfigOption.TCP.read(properties.getProperty(ConfigOption.TCP.key)));
            properties.setProperty(ConfigOption.PROTOCOL.key, udp ? (tcp ? "auto" : "quic") : (tcp ? "tcp" : "vanilla"));
        }
        Object old = properties.remove("quic.congestion");
        if (old != null) properties.putIfAbsent(ConfigOption.CONGESTION.key, old);
        Object batch = properties.remove("quic.batchSmallWrites");
        if (batch != null) properties.putIfAbsent(ConfigOption.BATCH.key, batch);
        String quic = (String) properties.remove("quic.resumeGraceSeconds");
        String tcp = (String) properties.remove("tcp.resumeGraceSeconds");
        if ((quic != null || tcp != null) && !properties.containsKey(ConfigOption.GRACE.key)) {
            // Missing or invalid legacy values default to 15. Never extend an explicit limit.
            int seconds = Math.min(Integer.parseInt(ConfigOption.GRACE.read(quic)),
                    Integer.parseInt(ConfigOption.GRACE.read(tcp)));
            properties.setProperty(ConfigOption.GRACE.key, Integer.toString(seconds));
        }
    }

    /** Raw preference, including options currently disabled by a parent switch. */
    public String value(ConfigOption option) {
        return values.get(option);
    }

    public KeelConfig with(Map<ConfigOption, String> edits) {
        Properties properties = toProperties();
        edits.forEach((option, raw) -> properties.setProperty(option.key, option.validate(raw)));
        return new KeelConfig(properties);
    }

    /** Loads {@code file}, writing a file with defaults first if it does not exist. */
    public static KeelConfig load(Path file) throws IOException {
        Properties properties = new Properties();
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                properties.load(in);
            }
        } else {
            Files.createDirectories(file.getParent());
            try (OutputStream out = Files.newOutputStream(file)) {
                DEFAULTS.toProperties().store(out, "Keel configuration");
            }
        }
        return new KeelConfig(properties);
    }

    public boolean automaticProtocol() { return "auto".equals(value(ConfigOption.PROTOCOL)); }
    public boolean clientQuicEnabled() { return automaticProtocol() || "quic".equals(value(ConfigOption.PROTOCOL)); }
    public boolean clientTcpEnabled() { return automaticProtocol() || "tcp".equals(value(ConfigOption.PROTOCOL)); }

    /** Whether the server listens for QUIC connections. */
    public boolean quicEnabled() {
        return quicEnabled;
    }

    /** Offer Keel compression on TCP; never disables the vanilla listener. */
    public boolean tcpEnabled() {
        return tcpEnabled;
    }

    /** UDP port for QUIC; {@code 0} means the same port as the TCP listener. */
    public int quicPort() {
        return quicPort;
    }

    /** Congestion controller name: {@code cubic}, {@code bbr} or {@code newreno}. */
    public String congestion() {
        return congestion;
    }

    /** Shared QUIC and Keel TCP recovery deadline. Zero also disables transport switching. */
    public int resumeGraceSeconds() {
        return resumeGraceSeconds;
    }

    public boolean batchSmallWrites() { return batchSmallWrites; }

    /** QUIC head start before racing TCP. An earlier QUIC failure starts TCP immediately. */
    public int tcpDelayMillis() {
        return tcpDelayMillis;
    }

    /** Deadline for QUIC negotiation, including the Keel hello. */
    public int quicTimeoutMillis() {
        return quicTimeoutMillis;
    }

    /** Offer session-local chunk deduplication on Keel connections. */
    public boolean chunkCacheEnabled() {
        return chunkCacheEnabled;
    }

    /** Keep a bounded history on the server to send sparse terrain edits. */
    public boolean chunkDeltas() {
        return chunkCacheEnabled && chunkDeltas;
    }

    /** A listener can outlive a change to the negotiated cache switch. */
    public boolean deltaHistoryEnabled() { return chunkDeltas; }

    /** Allow the client to retain terrain and lighting across logins. */
    public boolean persistentChunks() {
        return chunkCacheEnabled && persistentChunks;
    }

    /** Rank pending chunks before vanilla builds the next batch. */
    public boolean prioritizeChunks() {
        return prioritizeChunks;
    }

    public boolean flightDeferral() { return prioritizeChunks && flightDeferral; }
    public boolean interactionAware() { return prioritizeChunks && interactionAware; }
    public int interactionHoldMillis() { return interactionHoldMillis; }
    public int targetQueueMillis() { return targetQueueMillis; }
    public boolean heightmaps() { return chunkCacheEnabled && heightmaps; }
    public boolean chunkRetention() { return chunkCacheEnabled && chunkRetention; }
    public boolean adaptiveCompression() { return chunkCacheEnabled && adaptiveCompression; }
    public boolean regionalOffers() { return chunkCacheEnabled && regionalOffers; }
    public Set<String> publicChannels() { return publicChannels; }

    /** Offer lossless clientbound entity and light updates on Keel connections. */
    public boolean playCompression() {
        return playCompression;
    }

    /** zstd level used for outgoing frames. */
    public int compressionLevel() {
        return compressionLevel;
    }

    /** zstd window size (log2) used for outgoing frames. */
    public int compressionWindowLog() {
        return compressionWindowLog;
    }

    /** Largest zstd window (log2) a peer may make us allocate. */
    public int maxPeerWindowLog() {
        return maxPeerWindowLog;
    }

    /** Whether to record a packet trace of every remote connection from startup. */
    public boolean traceEnabled() {
        return traceEnabled;
    }

    /** Size limit of each trace file in MiB; recording stops when it is reached. */
    public int traceMaxMegabytes() {
        return traceMaxMegabytes;
    }

    private Properties toProperties() {
        Properties properties = new Properties();
        values.forEach((option, value) -> properties.setProperty(option.key, value));
        return properties;
    }
}
