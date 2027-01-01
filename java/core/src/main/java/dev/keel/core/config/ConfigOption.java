package dev.keel.core.config;

import dev.keel.core.log.KeelLog;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import static dev.keel.core.config.ConfigOption.Apply.*;
import static dev.keel.core.config.ConfigOption.Group.*;
import static dev.keel.core.config.ConfigOption.Side.*;

/** The file parser, editor and server validation use the same keys and bounds. */
public enum ConfigOption {
    QUIC(NETWORK, SERVER, RESTART, "quic.enabled", true),
    PORT(NETWORK, BOTH, RESTART, "quic.port", 0, 0, 65535),
    TCP(NETWORK, SERVER, RESTART, "tcp.enabled", true),
    CONGESTION(NETWORK, BOTH, RESTART, "network.congestion", Kind.CONTROLLER, "bbr", 0, 7),
    GRACE(NETWORK, BOTH, RESTART, "quic.resumeGraceSeconds", 15, 0, 15),
    BATCH(NETWORK, SERVER, CONNECT, "network.batchSmallWrites", true),
    DELAY(NETWORK, CLIENT, CONNECT, "connect.tcpDelayMillis", 250, 0, 30000),
    TIMEOUT(NETWORK, CLIENT, CONNECT, "connect.quicTimeoutMillis", 1500, 100, 30000),

    LEVEL(COMPRESSION, BOTH, CONNECT, "compression.level", 3, -7, 19),
    WINDOW(COMPRESSION, BOTH, CONNECT, "compression.windowLog", 22, 10, 27),
    PEER_WINDOW(COMPRESSION, BOTH, CONNECT, "compression.maxPeerWindowLog", 24, 10, 27),
    PLAY(COMPRESSION, BOTH, CONNECT, "compression.play", true),
    ADAPTIVE(COMPRESSION, BOTH, CONNECT, "compression.adaptive", false),

    CACHE(TERRAIN, BOTH, CONNECT, "chunkCache.enabled", true),
    RETENTION(TERRAIN, BOTH, CONNECT, "chunkCache.retention", true),
    DELTA(TERRAIN, SERVER, RESTART, "chunkCache.delta", true),
    HEIGHTMAPS(TERRAIN, BOTH, CONNECT, "chunkCache.heightmaps", true),
    PERSISTENT(TERRAIN, CLIENT, CONNECT, "chunkCache.persistent", true),
    REGIONAL(TERRAIN, BOTH, CONNECT, "chunkCache.regionalOffers", true),

    PRIORITIZE(SCHEDULING, SERVER, LIVE, "chunks.prioritize", true),
    FLIGHT(SCHEDULING, SERVER, LIVE, "chunks.flightDeferral", true),
    INTERACTION(SCHEDULING, SERVER, LIVE, "chunks.interactionAware", true),
    HOLD(SCHEDULING, SERVER, LIVE, "chunks.interactionHoldMillis", 500, 50, 3000),
    QUEUE(SCHEDULING, SERVER, LIVE, "chunks.targetQueueMillis", 40, 10, 200),

    CHANNELS(PAYLOAD, BOTH, RESTART, "payloadCache.channels", Kind.LIST, "", 0, 8191),
    TRACE(RECORDING, BOTH, LIVE, "trace.enabled", false),
    TRACE_LIMIT(RECORDING, BOTH, LIVE, "trace.maxMegabytes", 512, 1, 65536),

    // Append new options to preserve config_v1 wire IDs. The editor groups them for display.
    TCP_GRACE(NETWORK, BOTH, RESTART, "tcp.resumeGraceSeconds", 15, 0, 15),
    PROTOCOL(NETWORK, CLIENT, CONNECT, "network.protocol", Kind.PROTOCOL, "auto", 0, 7);

    public enum Group { NETWORK, COMPRESSION, TERRAIN, SCHEDULING, PAYLOAD, RECORDING }
    public enum Side { CLIENT, SERVER, BOTH }
    public enum Apply { LIVE, CONNECT, RESTART }
    public enum Kind { FLAG, INTEGER, CONTROLLER, LIST, PROTOCOL }

    private static final Pattern CHANNEL = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+|legacy:[A-Za-z0-9_.|:-]{1,20}");

    public final Group group;
    public final Side side;
    public final Apply serverApply;
    public final String key;
    public final Kind kind;
    public final String fallback;
    public final int min;
    public final int max;

    ConfigOption(Group group, Side side, Apply apply, String key, boolean value) {
        this(group, side, apply, key, Kind.FLAG, Boolean.toString(value), 0, 5);
    }

    ConfigOption(Group group, Side side, Apply apply, String key, int value, int min, int max) {
        this(group, side, apply, key, Kind.INTEGER, Integer.toString(value), min, max);
    }

    ConfigOption(Group group, Side side, Apply apply, String key, Kind kind, String fallback, int min, int max) {
        this.group = group;
        this.side = side;
        this.serverApply = apply;
        this.key = key;
        this.kind = kind;
        this.fallback = fallback;
        this.min = min;
        this.max = max;
    }

    public boolean allowed(Side scope, boolean owner) {
        return (scope == BOTH || side == BOTH || side == scope) && (group != RECORDING || owner);
    }

    /** Reject the whole edit on malformed input. Old files retain their lenient parsing rules. */
    public String validate(String raw) {
        String value = raw.trim();
        switch (kind) {
            case FLAG:
                if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) return value.toLowerCase(Locale.ROOT);
                break;
            case INTEGER:
                int number = Integer.parseInt(value);
                if (number >= min && number <= max) return Integer.toString(number);
                break;
            case CONTROLLER:
                if (CongestionControl.fromName(value).name().equalsIgnoreCase(value)) return value.toLowerCase(Locale.ROOT);
                break;
            case PROTOCOL:
                switch (value.toLowerCase(Locale.ROOT)) {
                    case "auto": case "tcp": case "quic": case "vanilla": return value.toLowerCase(Locale.ROOT);
                    default: throw new IllegalArgumentException(key);
                }
            case LIST:
                if (value.length() <= max) return channels(value, true);
                break;
            default: throw new AssertionError(kind);
        }
        throw new IllegalArgumentException(key);
    }

    String read(String raw) {
        if (raw == null) return fallback;
        if (kind == Kind.LIST) return channels(raw, false);
        if (kind == Kind.CONTROLLER) return raw.trim();
        try {
            return validate(raw);
        } catch (IllegalArgumentException e) {
            if (kind != Kind.FLAG) return fallback;
            KeelLog.warn("Invalid boolean for " + key + ", using false");
            return "false";
        }
    }

    private static String channels(String value, boolean strict) {
        if (value.isEmpty()) return "";
        Set<String> names = new LinkedHashSet<>();
        for (String entry : value.split(",", -1)) {
            String name = entry.trim();
            if (names.size() < 64 && name.length() <= 127 && CHANNEL.matcher(name).matches()) names.add(name);
            else if (strict) throw new IllegalArgumentException(CHANNELS.key);
        }
        return String.join(",", names);
    }
}
