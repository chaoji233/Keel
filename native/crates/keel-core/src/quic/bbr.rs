//! Bounded probing for an established BBR path whose historical minimum RTT
//! predates a sustained latency increase. Quinn retains its own recovery state.
use std::any::Any;
use std::sync::Arc;
use std::time::{Duration, Instant};

use quinn::congestion::{Bbr, BbrConfig, Controller, ControllerFactory, ControllerMetrics};
use quinn_proto::RttEstimator;

pub(super) struct PathBbr;

const MAX_PROBE_PACKETS: u64 = 16;

impl ControllerFactory for PathBbr {
    fn build(self: Arc<Self>, _now: Instant, mtu: u16) -> Box<dyn Controller> {
        Box::new(Sender {
            bbr: Bbr::new(Arc::new(BbrConfig::default()), mtu),
            mtu: u64::from(mtu),
            probe: None,
        })
    }
}

#[derive(Clone)]
struct Sender {
    bbr: Bbr,
    mtu: u64,
    probe: Option<Probe>,
}

#[derive(Clone)]
struct Probe {
    low: Duration,
    high: Duration,
    start: Instant,
    acked: u64,
    rounds: u8,
}

impl Sender {
    fn observe(&mut self, now: Instant, sent: Instant, bytes: u64, rtt: Duration, min: Duration) {
        // Quinn's BBR can settle at four datagrams when its BDP estimate
        // still uses a near-zero login RTT. Leave ordinary paths alone.
        if self.bbr.window() >= self.mtu * MAX_PROBE_PACKETS
            || rtt < Duration::from_millis(50)
            || min > rtt / 4
        {
            self.probe = None;
            return;
        }
        let current = self.window();
        let probe = self.probe.get_or_insert(Probe {
            low: rtt,
            high: rtt,
            start: now,
            acked: 0,
            rounds: 0,
        });
        probe.low = probe.low.min(rtt);
        probe.high = probe.high.max(rtt);
        if probe.high - probe.low > Duration::from_millis(8)
            || now.duration_since(probe.start) > probe.low * 3
        {
            self.probe = None;
            return;
        }
        probe.acked += bytes;
        // Require a full flight and an ACK for a packet sent after the last
        // step. A train of delayed ACKs cannot buy consecutive increments.
        if sent < probe.start
            || probe.acked < current
            || now.duration_since(probe.start) < probe.high
        {
            return;
        }
        probe.start = now;
        probe.acked = 0;
        probe.rounds = probe.rounds.saturating_add(1);
    }
}

impl Controller for Sender {
    fn on_sent(&mut self, now: Instant, bytes: u64, last_packet_number: u64) {
        self.bbr.on_sent(now, bytes, last_packet_number);
        if self
            .probe
            .as_ref()
            .is_some_and(|p| now.duration_since(p.start) > p.low * 3)
        {
            self.probe = None;
        }
    }

    fn on_ack(
        &mut self,
        now: Instant,
        sent: Instant,
        bytes: u64,
        app_limited: bool,
        rtt: &RttEstimator,
    ) {
        self.bbr.on_ack(now, sent, bytes, app_limited, rtt);
        self.observe(now, sent, bytes, rtt.get(), rtt.min());
    }

    fn on_end_acks(
        &mut self,
        now: Instant,
        in_flight: u64,
        app_limited: bool,
        largest: Option<u64>,
    ) {
        self.bbr.on_end_acks(now, in_flight, app_limited, largest);
        if self.bbr.window() >= MAX_PROBE_PACKETS * self.mtu {
            self.probe = None;
        }
    }

    fn on_congestion_event(
        &mut self,
        now: Instant,
        sent: Instant,
        persistent: bool,
        lost_bytes: u64,
    ) {
        self.probe = None;
        self.bbr
            .on_congestion_event(now, sent, persistent, lost_bytes);
    }

    fn on_mtu_update(&mut self, mtu: u16) {
        self.probe = None;
        self.mtu = u64::from(mtu);
        self.bbr.on_mtu_update(mtu);
    }

    fn window(&self) -> u64 {
        let window = self.bbr.window();
        let Some(probe) = &self.probe else {
            return window;
        };
        // Start probing after three full flights. Keep only the increments,
        // never a previous window that could mask a reduction by BBR.
        let extra = u64::from(probe.rounds.saturating_sub(2)) * self.mtu;
        window + extra.min((MAX_PROBE_PACKETS * self.mtu).saturating_sub(window))
    }

    fn metrics(&self) -> ControllerMetrics {
        let mut metrics = self.bbr.metrics();
        metrics.congestion_window = self.window();
        metrics
    }

    fn clone_box(&self) -> Box<dyn Controller> {
        Box::new(self.clone())
    }
    fn initial_window(&self) -> u64 {
        self.bbr.initial_window()
    }
    fn into_any(self: Box<Self>) -> Box<dyn Any> {
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MTU: u64 = 1452;
    const RTT: Duration = Duration::from_millis(85);
    const MIN: Duration = Duration::from_micros(100);

    fn sender(packets: u64) -> Sender {
        let mut config = BbrConfig::default();
        config.initial_window(packets * MTU);
        Sender {
            bbr: Bbr::new(Arc::new(config), 1452),
            mtu: MTU,
            probe: None,
        }
    }

    fn probing(now: Instant) -> Sender {
        let mut path = sender(4);
        for i in 0..=3 {
            let ack = now + i * RTT;
            path.observe(ack, ack - RTT, path.window(), RTT, MIN);
        }
        assert_eq!(path.window(), 5 * MTU);
        path
    }

    #[test]
    fn growth_requires_new_flights_and_is_bounded() {
        let now = Instant::now();
        let mut path = sender(4);
        for i in 0..=20u32 {
            let ack = now + i * RTT;
            let window = path.window();
            for _ in 0..window / MTU {
                path.observe(ack, ack - RTT, MTU, RTT, MIN);
            }
            let expected = (4 + u64::from(i.saturating_sub(2))).min(16) * MTU;
            assert_eq!(path.window(), expected);
            assert_eq!(path.metrics().congestion_window, expected);
        }
    }

    #[test]
    fn delayed_acks_and_sparse_traffic_cannot_start_a_probe() {
        for (rtt, min, bytes, delay) in [
            (RTT, MIN, MTU * 4, RTT * 6),
            (RTT, MIN, 100, RTT),
            (RTT, RTT / 2, MTU * 4, RTT),
            (RTT / 2, MIN, MTU * 4, RTT / 2),
        ] {
            let mut path = sender(4);
            let now = Instant::now();
            for i in 0..=12 {
                let ack = now + i * rtt;
                path.observe(ack, ack - delay, bytes, rtt, min);
                assert_eq!(path.window(), 4 * MTU);
            }
        }
    }

    #[test]
    fn changing_path_or_idle_period_withdraws_the_probe() {
        let now = Instant::now();
        for sign in [1, -1] {
            let mut path = probing(now);
            for i in 1..=3 {
                let sample = Duration::from_millis((85i64 + sign * i * 3).unsigned_abs());
                path.observe(now + 4 * RTT, now + 3 * RTT, MTU, sample, MIN);
            }
            assert_eq!(path.window(), path.bbr.window());
        }
        let mut path = probing(now);
        path.on_sent(now + RTT * 7, MTU, 42);
        assert_eq!(path.window(), path.bbr.window());
        let mut path = probing(now);
        path.on_mtu_update(1200);
        assert_eq!(path.window(), path.bbr.window());
    }

    #[test]
    fn loss_or_ecn_immediately_restores_the_original_window() {
        let now = Instant::now();
        for (persistent, lost) in [(false, 0), (false, MTU), (true, MTU)] {
            let mut path = probing(now);
            path.on_congestion_event(now + 4 * RTT, now + 3 * RTT, persistent, lost);
            assert_eq!(path.window(), path.bbr.window());
            path.observe(now + 5 * RTT, now + 4 * RTT, MTU * 4, RTT, MIN);
            assert_eq!(path.window(), path.bbr.window());
        }
    }

    #[test]
    fn a_recovered_bbr_window_clears_all_probe_credit() {
        let now = Instant::now();
        let mut path = probing(now);
        path.bbr = sender(12).bbr;
        assert_eq!(path.window(), 13 * MTU);
        path.bbr = sender(4).bbr;
        assert_eq!(path.window(), 5 * MTU);
        path.bbr = sender(32).bbr;
        path.on_end_acks(now + 4 * RTT, 0, true, None);
        assert_eq!(path.window(), 32 * MTU);
        assert!(path.probe.is_none());
    }
}
