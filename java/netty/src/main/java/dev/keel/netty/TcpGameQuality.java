package dev.keel.netty;

import java.util.Arrays;

/** One sample per second. Only a sustained problem warrants opening a second socket. */
final class TcpGameQuality {
    static final int BURST = 4096;
    private long sent, lost;
    private int bad, good, constrained;
    private long delivery;
    private boolean testDelivery;
    private final long[] downloadRtts = new long[5];
    private int downloadIndex;
    private long latest, floor;
    private boolean outage;
    private long lastIncoming, lastOutgoing, lastProgress, lastCheck;
    private int unanswered;
    private long lastProbe = Long.MIN_VALUE;
    private long switched, tcpRtt;

    static int largeReads(int bytes) {
        // Estimate MTU-sized reads in a coalesced callback. Ignore a small tail.
        return bytes < 900 ? 0 : 1 + (bytes - 900) / 1452;
    }

    void delivery(long bytes, int largeReads) {
        delivery = bytes;
        // A paced chunk download can saturate a shaped link without a large RTT spike.
        boolean busy = largeReads >= 8 && bytes >= 16384 && bytes <= 524288;
        constrained = busy ? Math.min(5, constrained + 1) : 0;
    }

    int probeBytes() { return testDelivery ? BURST : 0; }

    // QUIC already sends keepalives. Only infer a blackout when writes are still going out.
    boolean stalled(long nowMillis, long incoming, long outgoing, long rttMicros) {
        if (incoming != lastIncoming || outgoing < lastOutgoing || lastOutgoing == 0) {
            lastProgress = nowMillis;
            unanswered = 0;
        } else if (outgoing > lastOutgoing) {
            // Count at most one short polling interval before the first unanswered send.
            if (unanswered == 0) lastProgress = Math.max(lastCheck, nowMillis - 250);
            unanswered = Math.min(2, unanswered + 1);
        }
        lastIncoming = incoming;
        lastOutgoing = outgoing;
        lastCheck = nowMillis;
        long patience = Math.max(1000, Math.min(5000, rttMicros / 200));
        return unanswered >= 2 && nowMillis - lastProgress >= patience;
    }

    boolean outage() { return outage; }

    boolean sample(long second, boolean tcp, boolean recovering, long rtt, long minimum,
                   long packets, long losses, long queued) {
        long count = packets - sent, drops = losses - lost;
        sent = packets;
        lost = losses;
        latest = rtt;
        if (constrained != 0) {
            downloadRtts[downloadIndex] = rtt;
            downloadIndex = (downloadIndex + 1) % downloadRtts.length;
        }
        floor = minimum;
        boolean congested = queued >= 65536 || (count >= 8 && drops > 0 && drops * 10 >= count);
        boolean slow = rtt >= 200000 || (minimum > 0 && rtt >= minimum + 75000)
                || (constrained > 0 && rtt >= minimum + 12000);
        boolean newlyDown = recovering && !outage;
        outage = recovering;
        bad = congested || slow ? Math.min(5, bad + 1) : 0;
        good = !recovering && !congested && rtt > 0 && rtt <= returnLimit() ? Math.min(10, good + 1) : 0;
        if (tcp) return second - switched >= 120 && good >= 10;
        if (!recovering && bad < 5) return false;
        if (!newlyDown && lastProbe != Long.MIN_VALUE && second - lastProbe < (recovering ? 2 : 30)) return false;
        lastProbe = second;
        testDelivery = !recovering && constrained >= downloadRtts.length;
        return true;
    }

    boolean better(long[] samples) {
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        tcpRtt = sorted[sorted.length / 2];
        long reference = latest;
        if (testDelivery) {
            // One quiet second or a single queue spike can distort the download comparison.
            long[] recent = downloadRtts.clone();
            Arrays.sort(recent);
            reference = recent[recent.length / 2];
        }
        boolean faster = tcpRtt + 15000 <= reference && tcpRtt * 10 <= reference * 7;
        long worst = sorted[sorted.length - 1];
        // The last sample covers two consecutive 4 KiB replies. Require a 50% gain
        // and cap the added delay even if the download would be much faster.
        boolean moreCapacity = testDelivery && samples[2] * delivery * 3 < 2L * BURST * 2000000
                && worst <= reference + Math.min(10000, reference / 5) && worst <= latest + 15000;
        return outage || (bad >= 5 && ((faster && worst < Math.min(latest, reference)) || moreCapacity));
    }

    void switched(long second) {
        switched = second;
        good = bad = constrained = unanswered = 0;
        outage = false;
        lastProbe = second;
    }

    long returnLimit() {
        return Math.min(Math.max(30000, floor + 30000), Math.max(25000, tcpRtt + 10000));
    }
}
