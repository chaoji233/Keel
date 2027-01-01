package dev.keel.core.config;

import dev.keel.core.config.ConfigMessage.Action;
import dev.keel.core.config.ConfigOption.Side;
import dev.keel.core.log.KeelLog;

import java.io.IOException;
import java.util.ConcurrentModificationException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** The platform supplies the current explicit OP level on every request, including saves. */
public final class ConfigService {
    private final ConfigStore store;
    private final Consumer<Set<ConfigOption>> updateConnections;

    public ConfigService(ConfigStore store, Consumer<Set<ConfigOption>> updateConnections) {
        this.store = store;
        this.updateConnections = updateConnections;
    }

    public ConfigMessage open(int level) {
        return level < 2 ? ConfigMessage.empty(Action.OPEN) : snapshot(Action.OPEN, Side.SERVER, level >= 4);
    }

    public ConfigMessage receive(ConfigMessage request, int level) {
        if (level < 2) return ConfigMessage.empty(Action.DENIED);
        return save(request, Side.SERVER, level >= 4);
    }

    private static String display(ConfigOption option, String value) {
        return option == ConfigOption.CONGESTION
                ? CongestionControl.fromName(value).name().toLowerCase(Locale.ROOT) : value;
    }

    ConfigMessage snapshot(Action action, Side scope, boolean owner) {
        if (store == null) return ConfigMessage.empty(Action.FAILED);
        synchronized (store) {
            Map<ConfigOption, String> values = new EnumMap<>(ConfigOption.class);
            Map<ConfigOption, String> running = new EnumMap<>(ConfigOption.class);
            for (ConfigOption option : ConfigOption.values()) {
                if (!option.allowed(scope, owner)) continue;
                String value = display(option, store.saved().value(option));
                values.put(option, value);
                String current = display(option, store.server().value(option));
                if (scope != Side.CLIENT && !current.equals(value)) running.put(option, current);
            }
            return new ConfigMessage(action, store.revision(), values, running);
        }
    }

    ConfigMessage save(ConfigMessage message, Side scope, boolean owner) {
        if (store == null) return ConfigMessage.empty(Action.FAILED);
        if (message.action != Action.EDIT || !message.running.isEmpty()) return ConfigMessage.empty(Action.INVALID);
        try {
            store.save(message.revision, scope, owner, message.values);
            Set<ConfigOption> edits = message.values.keySet();
            if (edits.contains(ConfigOption.TRACE) || edits.contains(ConfigOption.TRACE_LIMIT)
                    || edits.contains(ConfigOption.BATCH) || edits.contains(ConfigOption.QUIC)
                    || edits.contains(ConfigOption.TCP)) {
                updateConnections.accept(edits);
            }
            return snapshot(Action.SAVED, scope, owner);
        } catch (ConcurrentModificationException e) {
            return ConfigMessage.empty(Action.STALE);
        } catch (SecurityException e) {
            return ConfigMessage.empty(Action.DENIED);
        } catch (IllegalArgumentException e) {
            return ConfigMessage.empty(Action.INVALID);
        } catch (IOException e) {
            KeelLog.error("Cannot save Keel configuration", e);
            return ConfigMessage.empty(Action.FAILED);
        }
    }
}
