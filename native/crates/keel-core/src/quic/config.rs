//! Transport tuning shared by servers and clients.

use std::sync::Arc;
use std::time::Duration;

use quinn::congestion::{CubicConfig, NewRenoConfig};
use quinn::{IdleTimeout, TransportConfig, VarInt};

use super::QuicError;

/// Congestion controller used for outgoing data.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Congestion {
    /// CUBIC (RFC 9438). Loss-based alternative for shared networks.
    Cubic,
    /// BBR. The game scheduler separately bounds terrain queued on the stream.
    #[default]
    Bbr,
    /// NewReno (RFC 9002). Mostly useful as a baseline for measurements.
    NewReno,
}

/// QUIC transport parameters.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransportSettings {
    /// Congestion controller for outgoing data.
    pub congestion: Congestion,
    /// Idle timeout of each physical QUIC connection.
    pub idle_timeout: Duration,
    /// Recovery budget per interruption. Zero disables recovery.
    pub resume_grace: Duration,
    /// Interval of keep-alive packets; must be shorter than `idle_timeout`.
    pub keep_alive_interval: Duration,
    /// Per-stream receive window in bytes.
    pub stream_receive_window: u32,
    /// Connection-wide receive window in bytes.
    pub receive_window: u32,
    /// Maximum amount of unacknowledged data in flight, in bytes.
    pub send_window: u64,
}

impl Default for TransportSettings {
    fn default() -> Self {
        Self {
            congestion: Congestion::default(),
            idle_timeout: Duration::from_secs(8),
            resume_grace: Duration::from_secs(15),
            keep_alive_interval: Duration::from_millis(500),
            // Chunk loading produces multi-megabyte bursts; small windows would throttle
            // them to one window per round trip.
            stream_receive_window: 4 << 20,
            receive_window: 8 << 20,
            send_window: 1 << 20,
        }
    }
}

impl TransportSettings {
    pub(super) fn to_quinn(&self) -> Result<Arc<TransportConfig>, QuicError> {
        let idle_timeout = IdleTimeout::try_from(self.idle_timeout)
            .map_err(|_| QuicError::Config("idle timeout out of range".into()))?;
        let mut config = TransportConfig::default();
        config
            .max_idle_timeout(Some(idle_timeout))
            .keep_alive_interval(Some(self.keep_alive_interval))
            .stream_receive_window(VarInt::from_u32(self.stream_receive_window))
            .receive_window(VarInt::from_u32(self.receive_window))
            .send_window(self.send_window)
            // Only small, replaceable progress reports use QUIC datagrams.
            .datagram_receive_buffer_size(Some(4096))
            .datagram_send_buffer_size(4096)
            // Allow brief reordering on jittery paths before packet-based loss detection.
            .packet_threshold(12)
            .max_concurrent_bidi_streams(VarInt::from_u32(1))
            .max_concurrent_uni_streams(VarInt::from_u32(0));
        match self.congestion {
            Congestion::Cubic => {
                config.congestion_controller_factory(Arc::new(CubicConfig::default()))
            }
            Congestion::Bbr => config.congestion_controller_factory(Arc::new(super::bbr::PathBbr)),
            Congestion::NewReno => {
                config.congestion_controller_factory(Arc::new(NewRenoConfig::default()))
            }
        };
        Ok(Arc::new(config))
    }
}
