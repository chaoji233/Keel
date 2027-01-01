package dev.keel.core.config;

import dev.keel.core.config.ConfigMessage.Action;
import dev.keel.core.config.ConfigOption.Apply;
import dev.keel.core.config.ConfigOption.Side;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/** UI-independent draft. Only a local user action can write the local store. */
public final class ConfigEditor {
    public interface Labels {
        String get(String key, Object... args);
    }

    // Display order is independent of the stable config_v1 wire IDs.
    private static final List<ConfigOption> NETWORK_ORDER = Arrays.asList(
            ConfigOption.PROTOCOL, ConfigOption.QUIC, ConfigOption.TCP, ConfigOption.CONGESTION, ConfigOption.PORT,
            ConfigOption.GRACE, ConfigOption.TCP_GRACE, ConfigOption.DELAY, ConfigOption.TIMEOUT, ConfigOption.BATCH);

    private final ConfigService local;
    private final Labels labels;
    private final Map<ConfigOption, String> edits = new EnumMap<>(ConfigOption.class);
    private final List<ConfigOption> matches = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();
    private ConfigMessage remote, original;
    private Side scope;
    private ConfigOption invalid;
    private String group, query, notice;
    private boolean error;
    private int waiting;

    public ConfigEditor(ConfigService local, Labels labels, boolean host, ConfigMessage open) {
        this.local = local;
        this.labels = labels;
        if (!host && open != null && open.action == Action.OPEN && !open.values.isEmpty() && validSnapshot(open)) {
            remote = open;
        }
        select(host ? Side.BOTH : remote != null ? Side.SERVER : Side.CLIENT);
        if (!host && open != null && open.action == Action.FAILED) {
            error = true;
            notice = "failed";
        }
    }

    // Validate peer-supplied values before they reach numeric sliders and cycle buttons.
    private static boolean validSnapshot(ConfigMessage snapshot) {
        if (!snapshot.values.keySet().containsAll(snapshot.running.keySet())) return false;
        try {
            for (ConfigOption key : snapshot.values.keySet()) {
                if (!key.allowed(Side.SERVER, true)) return false;
                String value = snapshot.values.get(key);
                if (!key.validate(value).equals(value)) return false;
            }
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public Side scope() { return scope; }
    public boolean tabs() { return remote != null; }
    public boolean busy() { return waiting > 0; }
    public boolean dirty() { return !edits.isEmpty(); }
    public boolean changed(ConfigOption key) { return edits.containsKey(key); }
    public boolean invalid(ConfigOption key) { return invalid == key; }
    public boolean pending(ConfigOption key) { return original.running.containsKey(key); }
    public String value(ConfigOption key) { return edits.getOrDefault(key, original.values.get(key)); }
    public String running(ConfigOption key) { return original.running.get(key); }
    public String group() { return group; }
    public String query() { return query; }
    public List<String> groups() { return Collections.unmodifiableList(groups); }
    public List<ConfigOption> matches() { return Collections.unmodifiableList(matches); }
    public String text(String key, Object... args) { return labels.get("keel.config." + key, args); }
    public static String id(Enum<?> key) { return key.name().toLowerCase(Locale.ROOT); }

    public boolean select(Side target) {
        if (busy() || scope == target || (scope != null && (!tabs() || target == Side.BOTH))) return false;
        if (dirty()) {
            notice = "save_first";
            error = true;
            return false;
        }
        scope = target;
        original = target == Side.SERVER ? remote : local.snapshot(Action.OPEN, scope, true);
        error = original.action == Action.FAILED;
        notice = error ? "failed" : "";
        groups.clear();
        groups.add("all");
        for (ConfigOption key : original.values.keySet()) {
            String name = id(key.group);
            if (!groups.contains(name)) groups.add(name);
        }
        filter("all", "");
        return true;
    }

    public void filter(String category, String search) {
        group = category;
        query = search;
        String needle = search.trim().toLowerCase(Locale.ROOT);
        matches.clear();
        for (ConfigOption key : original.values.keySet()) {
            String name = id(key.group);
            if (!group.equals("all") && !group.equals(name)) continue;
            if (needle.isEmpty()) {
                matches.add(key);
                continue;
            }
            String keywords = text(key.key) + " " + key.key + " " + text(name);
            if (key == ConfigOption.BATCH) keywords += " quic.batchSmallWrites Keel TCP 合并小数据包";
            if (key == ConfigOption.CONGESTION) {
                keywords += " quic.congestion tcp " + String.join(" ", choices(key));
            }
            if (key == ConfigOption.PROTOCOL) {
                keywords += " quic.enabled tcp.enabled auto " + text("protocol.auto");
            }
            if (keywords.toLowerCase(Locale.ROOT).contains(needle)) matches.add(key);
        }
        matches.sort(Comparator.comparing((ConfigOption key) -> key.group)
                .thenComparingInt(key -> key.group == ConfigOption.Group.NETWORK ? NETWORK_ORDER.indexOf(key) : 0));
    }

    public void edit(ConfigOption key, String value) {
        if (busy() || !original.values.containsKey(key)) return;
        if (value.equals(original.values.get(key))) edits.remove(key);
        else edits.put(key, value);
        notice = "";
        error = false;
        invalid = null;
        for (Map.Entry<ConfigOption, String> entry : edits.entrySet()) {
            try {
                entry.getKey().validate(entry.getValue());
            } catch (IllegalArgumentException e) {
                invalid = entry.getKey();
                break;
            }
        }
    }

    public boolean canReset() { return !busy() && matches.stream().anyMatch(o -> !o.fallback.equals(value(o))); }
    public boolean canSave() { return !busy() && dirty() && invalid == null; }
    public void reset() { for (ConfigOption key : matches) edit(key, key.fallback); }
    public String resetLabel() {
        return text(!query.trim().isEmpty() ? "reset_matches" : group.equals("all") ? "reset_all" : "reset");
    }

    public void submit(Consumer<ConfigMessage> send) {
        if (!canSave()) return;
        ConfigMessage request = new ConfigMessage(Action.EDIT, original.revision, edits, Collections.emptyMap());
        if (scope == Side.SERVER) {
            waiting = 120;
            notice = "saving";
            error = false;
            send.accept(request);
        } else result(local.save(request, scope, true));
    }

    public boolean receive(ConfigMessage message) {
        if (!busy() || scope != Side.SERVER || message.action == Action.OPEN || message.action == Action.EDIT) return false;
        if (message.action == Action.SAVED && (message.values.isEmpty() || !validSnapshot(message))) {
            result(ConfigMessage.empty(Action.INVALID));
        } else result(message);
        return true;
    }

    private void result(ConfigMessage response) {
        waiting = 0;
        error = response.action != Action.SAVED;
        if (error) {
            notice = id(response.action);
            return;
        }
        boolean reconnect = edits.keySet().stream().anyMatch(o -> apply(o) == Apply.CONNECT);
        original = response;
        if (scope == Side.SERVER) remote = response;
        edits.clear();
        filter(group, query);
        notice = !response.running.isEmpty() ? "pending" : reconnect ? "reconnect" : "saved";
    }

    public boolean tick() {
        if (!busy() || --waiting != 0) return false;
        notice = "timeout";
        error = true;
        return true;
    }

    public String unsaved() { return text("unsaved", edits.size()); }
    public String status() {
        if (invalid != null) return text("bad", text(invalid.key));
        if (!notice.isEmpty()) return text(notice);
        return dirty() ? unsaved() : text(original.running.isEmpty() ? "hint" : "pending");
    }

    public int statusColor() {
        return invalid != null || error ? 0xffff5555 : dirty() || !original.running.isEmpty() ? 0xffffcc55 : 0xffcccccc;
    }

    private Apply apply(ConfigOption option) {
        if (option.group == ConfigOption.Group.RECORDING) return Apply.LIVE;
        return scope == Side.CLIENT || option.side == Side.CLIENT ? Apply.CONNECT : option.serverApply;
    }

    public String timing(ConfigOption key) { return text(pending(key) ? "pending" : id(apply(key))); }

    public String detail(ConfigOption key) {
        String timing = timing(key);
        if (key == ConfigOption.BATCH) return "QUIC + Keel TCP · " + timing;
        if (key == ConfigOption.CONGESTION) return "QUIC + TCP · " + timing;
        if (pending(key) || invalid(key)) return timing;
        String protocol = value(ConfigOption.PROTOCOL);
        // Keep dependent values editable so users can prepare changes before enabling a transport.
        switch (key) {
            case PORT: case GRACE: case DELAY: case TIMEOUT:
                if (scope == Side.CLIENT ? "tcp".equals(protocol) || "vanilla".equals(protocol)
                        : "false".equals(value(ConfigOption.QUIC))) return text("requires_quic");
                break;
            case TCP_GRACE:
                if (scope == Side.CLIENT ? "quic".equals(protocol) || "vanilla".equals(protocol)
                        : "false".equals(value(ConfigOption.TCP))) return text("requires_tcp");
                break;
            default: break;
        }
        switch (key) {
            case PORT:
                if ("0".equals(value(key))) return text("game_port") + " · " + timing;
                break;
            case GRACE:
            case TCP_GRACE:
                if ("0".equals(value(key))) return text("off") + " · " + timing;
                break;
            case WINDOW:
            case PEER_WINDOW:
                try {
                    int exponent = Integer.parseInt(value(key).trim());
                    if (exponent < key.min || exponent > key.max) return timing;
                    int kib = 1 << (exponent - 10);
                    return (kib < 1024 ? kib + " KiB" : kib / 1024 + " MiB") + " · " + timing;
                } catch (IllegalArgumentException incomplete) {
                    return timing;
                }
            default: break;
        }
        return timing + (key.kind == ConfigOption.Kind.INTEGER ? "  ·  " + key.min + "–" + key.max : "");
    }

    public static int inputLength(ConfigOption key) { return key.kind == ConfigOption.Kind.LIST ? key.max : 11; }

    public List<String> choices(ConfigOption option) {
        switch (option.kind) {
            case FLAG: return Arrays.asList("true", "false");
            case CONTROLLER: return Arrays.asList("bbr", "cubic", "newreno");
            case PROTOCOL: return "vanilla".equals(original.values.get(option))
                    ? Arrays.asList("auto", "tcp", "quic", "vanilla") : Arrays.asList("auto", "tcp", "quic");
            default: return Collections.emptyList();
        }
    }

    public String show(ConfigOption option, String value) {
        switch (option.kind) {
            case FLAG: return text(Boolean.parseBoolean(value) ? "on" : "off");
            case CONTROLLER: return text("controller." + id(CongestionControl.fromName(value)));
            case PROTOCOL: return text("protocol." + value);
            case LIST: return value.isEmpty() ? text("empty") : value.length() > 80 ? value.substring(0, 77) + "..." : value;
            default: return value;
        }
    }
}
