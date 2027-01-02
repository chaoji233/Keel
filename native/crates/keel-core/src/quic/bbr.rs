//! Bounded probing for an established BBR path whose historical minimum RTT
//! predates a sustained latency increase. Quinn retains its own recovery state.
use std::any::Any;
use std::sync::Arc;
use std::time::{Duration, Instant};

use quinn::congestion::{Bbr, BbrConfig, Controller, ControllerFactory, ControllerMetrics};
use quinn_proto::RttEstimator;

pub(super) struct PathBbr;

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
    base: Duration,
    start: Instant,
    acked: u64,
    rounds: u8,
    window: u64,
}

impl Sender {
    fn observe(&mut self, now: Instant, sent: Instant, bytes: u64, rtt: Duration, min: Duration) {
        let window = self.bbr.window();
        // Quinn's BBR can settle at four datagrams when its BDP estimate
        // still uses a near-zero login RTT. Leave ordinary paths alone.
        if window >= self.mtu * 16 || rtt < Duration::from_millis(50) || min > rtt / 4 {
            self.probe = None;
            return;
        }
        let probe = self.probe.get_or_insert(Probe {
            base: rtt,
            start: now,
            acked: 0,
            rounds: 0,
            window: 0,
        });
        if rtt.abs_diff(probe.base) > Duration::from_millis(8)
            || now.duration_since(probe.start) > rtt * 3
        {
            self.probe = None;
            return;
        }
        probe.base = probe.base.min(rtt);
        probe.acked += bytes;
        // Require a full flight and an ACK for a packet sent after the last
        // step. A train of delayed ACKs cannot buy consecutive increments.
        let current = window.max(probe.window);
        if sent < probe.start || probe.acked < current || now.duration_since(probe.start) < rtt {
            return;
        }
        probe.start = now;
        probe.acked = 0;
        probe.rounds = probe.rounds.saturating_add(1);
        if probe.rounds >= 3 {
            probe.window = (current + self.mtu).min(16 * self.mtu);
        }
    }
}

impl Controller for Sender {
    fn on_sent(&mut self, now: Instant, bytes: u64, last_packet_number: u64) {
        self.bbr.on_sent(now, bytes, last_packet_number);
        if self
            .probe
            .as_ref()
            .is_some_and(|p| now.duration_since(p.start) > p.base * 3)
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
        self.bbr
            .window()
            .max(self.probe.as_ref().map_or(0, |p| p.window))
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
