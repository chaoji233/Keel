package dev.keel.netty;

import dev.keel.core.nativeio.QuicStats;
import dev.keel.netty.chunk.ChunkStats;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleFunction;
import java.util.function.ToIntFunction;

/** Client-side traffic comparison, independent of Minecraft's font and rendering APIs. */
public final class TrafficTable {
    public interface Labels {
        String get(String key, Object... args);
    }

    public static final int LINE = 10;
    private static final int COLUMN_GAP = 9;
    private static final int TOTALS_GAP = 2;
    private static final int SECTION_GAP = 3;
    private static final int TEXT = 0xFFE0E0E0;
    private static final int MUTED = 0xFFCCCCCC;
    private static final int ACCENT = 0xFF55FF55;
    private static final int EXTRA = 0xFFFFAA00;

    public static final class Row {
        private final int color;
        private final String[] cells;
        private final int[] offsets;
        private int y, width, gap;

        private Row(int color, String... cells) {
            this.color = color;
            this.cells = cells;
            offsets = new int[cells.length];
        }

        public int width() { return width; }
        public int y() { return y; }
        public int columns() { return cells.length; }
        public String cell(int i) { return cells[i]; }
        public int x(int i) { return 4 + offsets[i]; }
        public int color(int i) {
            return i == 3 || cells.length < 4 ? color : i == 1 ? MUTED : TEXT;
        }
    }

    private final List<Row> rows = new ArrayList<>(24);
    private final int[] right = new int[4];
    private int width, height;

    public void clear() { rows.clear(); }
    public int size() { return rows.size(); }
    public Row row(int i) { return rows.get(i); }
    public void message(String text) { rows.add(new Row(TEXT, text)); }

    public void layout(Labels labels, ConnectionMetrics metrics, QuicStats path,
                       TrafficWindow rx, TrafficWindow tx, TrafficWindow vanillaRx, TrafficWindow vanillaTx,
                       double udpRate, long udpBytes, TrafficWindow network, TrafficWindow vanillaNetwork,
                       boolean compact) {
        String duration = TrafficFormat.duration(System.currentTimeMillis() - metrics.openedMillis());
        String transport = metrics.quic() != null ? "Keel (QUIC)" : metrics.transport();
        rows.add(new Row(0xFFFFFFFF, transport, labels.get("keel.traffic.session", duration)
                + (metrics.tracing() ? " | REC" : "")));
        if (path != null) {
            rows.add(new Row(TEXT, labels.get("keel.traffic.latency", Math.round(path.rttMicros() / 1000.0)),
                    labels.get("keel.traffic.loss", TrafficFormat.percent(path.lostPackets(), path.sentPackets()))));
        }
        boolean compare = metrics.optimized();
        boolean quic = metrics.quic() != null;
        boolean hasNetwork = metrics.network() != null && (!quic || path != null);
        if (compact) {
            if (hasNetwork) {
                compactBandwidth(labels, "network_bandwidth", compare ? vanillaNetwork.rate() : 0, network.rate());
                networkSavings(labels, compare, network, vanillaNetwork, rx.bytes() + tx.bytes(),
                        vanillaRx.bytes() + vanillaTx.bytes(), true);
            } else {
                compactBandwidth(labels, "bandwidth", compare ? vanillaRx.rate() + vanillaTx.rate() : 0,
                        rx.rate() + tx.rate());
            }
            return;
        }
        streams(labels, compare, rx, tx, vanillaRx, vanillaTx);
        if (hasNetwork) {
            boolean mixed = metrics.route() != null && metrics.route().sent() > 0;
            String payload = mixed ? "keel.traffic.mixed_payload" : quic ? "keel.traffic.udp" : "keel.traffic.tcp_payload";
            rows.add(new Row(MUTED, labels.get(payload, TrafficFormat.rate(quic || mixed ? udpRate : rx.rate() + tx.rate())),
                    labels.get("keel.traffic.payload_total", TrafficFormat.bytes(quic || mixed ? udpBytes : rx.bytes() + tx.bytes()))));
            network(labels, metrics.network().family(), metrics.transport(), compare, network, vanillaNetwork,
                    rx.rate() + tx.rate(), rx.bytes() + tx.bytes(),
                    vanillaRx.rate() + vanillaTx.rate(), vanillaRx.bytes() + vanillaTx.bytes());
        }
        if (compare) {
            ChunkStats chunks = metrics.chunkStats();
            if (chunks != null && chunks.blocks() > 0) {
                rows.add(new Row(MUTED, labels.get("keel.traffic.cache"), TrafficFormat.percent(chunks.hits(), chunks.blocks())));
            }
        }
    }

    void network(Labels labels, String family, String transport, boolean compare,
                 TrafficWindow current, TrafficWindow vanilla, double streamRate, long streamBytes,
                 double baselineRate, long baselineBytes) {
        String vanillaTcp = labels.get("keel.traffic.vanilla_tcp");
        rows.add(new Row(MUTED, labels.get("keel.traffic.network", family), compare ? vanillaTcp : "",
                compare ? transport : vanillaTcp, compare ? labels.get("keel.traffic.saved") : ""));
        add(labels, "overhead_rate", vanilla.rate() - baselineRate, current.rate() - streamRate,
                compare, TrafficFormat::rate);
        add(labels, "network_bandwidth", vanilla.rate(), current.rate(), compare, TrafficTable::mbps);
        add(labels, "overhead_total", vanilla.bytes() - baselineBytes, current.bytes() - streamBytes,
                compare, TrafficFormat::bytes).gap = TOTALS_GAP;
        add(labels, "network_total", vanilla.bytes(), current.bytes(), compare, TrafficFormat::bytes);
        networkSavings(labels, compare, current, vanilla, streamBytes, baselineBytes, false);
    }

    private void networkSavings(Labels labels, boolean compare, TrafficWindow current, TrafficWindow vanilla,
                                long streamBytes, long baselineBytes, boolean compact) {
        if (compare && vanilla.bytes() > 0 && vanilla.bytes() >= baselineBytes && current.bytes() >= streamBytes) {
            savings(labels, vanilla.bytes(), current.bytes(), compact, "keel.traffic.total_saved", "keel.traffic.total_extra");
        }
    }

    void streams(Labels labels, boolean compare, TrafficWindow rx, TrafficWindow tx,
                 TrafficWindow vanillaRx, TrafficWindow vanillaTx) {
        header(labels, compare);
        add(labels, "download", vanillaRx.rate(), rx.rate(), compare, TrafficFormat::rate);
        add(labels, "upload", vanillaTx.rate(), tx.rate(), compare, TrafficFormat::rate);
        add(labels, "bandwidth", vanillaRx.rate() + vanillaTx.rate(), rx.rate() + tx.rate(), compare, TrafficTable::mbps);
        add(labels, "received", vanillaRx.bytes(), rx.bytes(), compare, TrafficFormat::bytes).gap = TOTALS_GAP;
        add(labels, "sent", vanillaTx.bytes(), tx.bytes(), compare, TrafficFormat::bytes);
        long baseline = vanillaRx.bytes() + vanillaTx.bytes();
        long total = rx.bytes() + tx.bytes();
        add(labels, "total", baseline, total, compare, TrafficFormat::bytes);
        if (!compare) rows.add(new Row(MUTED, labels.get("keel.traffic.tcp")));
    }

    /** Append the operator section to the measured client session. */
    public void server(Labels labels, ServerTraffic.Snapshot stats) {
        server(labels, stats, false);
    }

    void server(Labels labels, ServerTraffic.Snapshot stats, boolean compact) {
        Row title = new Row(0xFFFFFFFF, labels.get("keel.traffic.server", stats.optimized, stats.online));
        title.gap = SECTION_GAP;
        rows.add(title);
        long baseline = stats.vanillaRx + stats.vanillaTx;
        long total = stats.rx + stats.tx;
        if (compact) {
            compactBandwidth(labels, "bandwidth", stats.vanillaRate, stats.rate);
        } else {
            header(labels, true);
            add(labels, "bandwidth", stats.vanillaRate, stats.rate, true, TrafficTable::mbps);
            add(labels, "server_rx", stats.vanillaRx, stats.rx, true, TrafficFormat::bytes);
            add(labels, "server_tx", stats.vanillaTx, stats.tx, true, TrafficFormat::bytes);
            add(labels, "total", baseline, total, true, TrafficFormat::bytes);
        }
        savings(labels, baseline, total, compact, "keel.traffic.reduced", "keel.traffic.extra");
    }

    private static String mbps(double value) {
        return String.format(Locale.ROOT, "%.3f Mbps", value * 8 / 1_000_000);
    }

    private void compactBandwidth(Labels labels, String key, double baseline, double rate) {
        int color = baseline <= 0 || baseline == rate ? TEXT : rate > baseline ? EXTRA : ACCENT;
        rows.add(new Row(color, labels.get("keel.traffic." + key), mbps(rate) + compactChange(labels, baseline, rate)));
    }

    private static String compactChange(Labels labels, double baseline, double actual) {
        if (baseline <= 0) return "";
        String key = actual > baseline ? "keel.traffic.compact_extra" : "keel.traffic.compact_saved";
        return " (" + labels.get(key, percent(Math.abs(baseline - actual), baseline)) + ")";
    }

    private void header(Labels labels, boolean compare) {
        rows.add(new Row(MUTED, labels.get("keel.traffic.stream"), compare ? labels.get("keel.traffic.estimate") : "",
                labels.get("keel.traffic.actual"), compare ? labels.get("keel.traffic.saved") : ""));
    }

    private void savings(Labels labels, long baseline, long total, boolean compact, String saved, String extra) {
        long delta = baseline - total;
        String value = TrafficFormat.bytes(Math.abs(delta));
        if (compact) value += compactChange(labels, baseline, total);
        rows.add(new Row(delta < 0 ? EXTRA : ACCENT, labels.get(delta < 0 ? extra : saved), value));
    }

    private static String percent(double delta, double baseline) {
        return String.format(Locale.ROOT, "%.1f%%", delta * 100 / baseline);
    }

    private Row add(Labels labels, String label, double estimate, double actual, boolean compare,
                     DoubleFunction<String> format) {
        // Stream writes may still be queued when the QUIC path is sampled.
        // A negative difference cannot identify the cost of protocol headers.
        String saving = !compare ? "" : estimate <= 0 || actual < 0 ? "-" : percent(estimate - actual, estimate);
        Row row = new Row(actual == estimate || estimate <= 0 || actual < 0 ? TEXT : actual > estimate ? EXTRA : ACCENT,
                labels.get("keel.traffic." + label), !compare ? "" : estimate < 0 ? "-" : format.apply(estimate),
                actual < 0 ? "-" : format.apply(actual), saving);
        rows.add(row);
        return row;
    }

    /** Measure once per sample. The renderer only needs the cached coordinates and colors. */
    public void measure(ToIntFunction<String> font) {
        width = height = 0;
        Arrays.fill(right, 0);
        int previous = 0;
        for (Row row : rows) {
            if (previous != 0) height += previous != row.columns() ? SECTION_GAP : row.gap;
            previous = row.columns();
            row.y = 3 + height;
            height += LINE;
            if (row.columns() == 1) {
                width = Math.max(width, font.applyAsInt(row.cells[0]));
            } else if (row.columns() == 2) {
                row.offsets[1] = font.applyAsInt(row.cells[1]);
                width = Math.max(width, font.applyAsInt(row.cells[0]) + COLUMN_GAP + row.offsets[1]);
            } else {
                for (int i = 0; i < row.columns(); i++) {
                    int cell = font.applyAsInt(row.cells[i]);
                    row.offsets[i] = i == 0 ? 0 : cell;
                    right[i] = Math.max(right[i], cell);
                }
            }
        }
        // Reserve common value widths so rate and percentage changes don't shift the table.
        int rate = Math.max(font.applyAsInt("0.000 Mbps"), font.applyAsInt("0.00 KiB/s"));
        for (int i = 1; i <= 2; i++) if (right[i] > 0) right[i] = Math.max(right[i], rate);
        boolean compare = right[3] > 0;
        if (compare) right[3] = Math.max(right[3], font.applyAsInt("100.0%"));
        for (int i = 1; i < right.length; i++) right[i] += right[i - 1] + (right[i] == 0 ? 0 : COLUMN_GAP);
        width = Math.max(width, right[3]);
        // A long translated message can set the width. Keep the last visible column flush right.
        right[3] = width;
        if (!compare) right[2] = width;
        for (Row row : rows) {
            row.width = width;
            if (row.columns() == 2) {
                row.offsets[1] = width - row.offsets[1];
            } else {
                for (int i = 1; i < row.columns(); i++) row.offsets[i] = right[i] - row.offsets[i];
            }
        }
    }

    public float scale(int guiWidth, int guiHeight) {
        if (width <= 0 || height <= 0 || guiWidth <= 8 || guiHeight <= 8) return 0;
        return Math.min(1f, Math.min((guiWidth - 8f) / width, (guiHeight - 8f) / height));
    }
}
