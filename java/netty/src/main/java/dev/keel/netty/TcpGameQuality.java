package dev.keel.netty;

import java.util.Arrays;

/** One sample per second. Only a sustained problem warrants opening a second socket. */
final class TcpGameQuality {
    static final int BURST = 4096;
    private long sent, lost;
    private int bad, good, constrained;
    private long delivery;
    private boolean testDelivery;
    private long latest, floor;
    private boolean outage;
    private long lastIncoming, lastOutgoing;
    private int silent;
    private long lastProbe = Long.MIN_VALUE;
    private long switched, tcpRtt;

    void delivery(long bytes, int largeReads) {
        delivery = bytes;
        // A paced chunk download can saturate a shaped link without a large RTT spike.
        boolean busy = largeReads >= 8 && bytes >= 16384 && bytes <= 524288;
        constrained = busy ? Math.min(5, constrained + 1) : 0;
    }

    int probeBytes() { return testDelivery ? BURST : 0; }

    // QUIC already sends keepalives. Only infer a blackout when writes are still going out.
    boolean stalled(long incoming, long outgoing) {
        silent = incoming == lastIncoming && outgoing > lastOutgoing ? Math.min(5, silent + 1) : 0;
        lastIncoming = incoming;
        lastOutgoing = outgoing;
        return silent >= 5;
    }

    boolean sample(long second, boolean tcp, boolean recovering, long rtt, long minimum,
                   long packets, long losses, long queued) {
        long count = packets - sent, drops = losses - lost;
        sent = packets;
        lost = losses;
        latest = rtt;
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
        testDelivery = !recovering && constrained >= 5;
        return true;
    }

    boolean better(long[] samples) {
        long[] sorted = samples.clone();
        Arrays.sort(sorted);
        tcpRtt = sorted[sorted.length / 2];
        // A loss percentage alone does not predict TCP performance. Compare measured latencies.
        boolean faster = tcpRtt + 15000 <= latest && tcpRtt * 10 <= latest * 7;
        boolean moreCapacity = testDelivery && tcpRtt * delivery * 3 < BURST * 2000000L;
        return outage || (bad >= 5 && (faster || moreCapacity) && sorted[sorted.length - 1] < latest);
    }

    void switched(long second) {
        switched = second;
        good = bad = constrained = silent = 0;
        lastProbe = second;
    }

    long returnLimit() {
        return Math.min(Math.max(30000, floor + 30000), Math.max(25000, tcpRtt + 10000));
    }
}
