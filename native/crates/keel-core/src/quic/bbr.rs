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
