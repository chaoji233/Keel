//! QUIC byte-stream transport.
//!
//! A logical session presents one ordered stream to the codec. Each physical
//! QUIC connection carries one client-opened bidirectional stream. Recovery
//! can replace the connection without exposing a second login to Minecraft.
//! See `docs/protocol.md` for prefaces and the replay contract.
//!
//! Server certificates are self-signed and generated per endpoint. Clients do not
//! authenticate them at the TLS layer; protecting online-mode sessions against an
//! active man-in-the-middle relies on Minecraft's own login encryption, which Keel
//! keeps in place. See `docs/protocol.md` for the security discussion.

mod bbr;
mod client;
mod config;
mod connection;
mod recovery;
mod server;
mod socket;
mod stats;
mod tls;

use std::sync::Arc;

pub use client::connect;
pub use config::{Congestion, TransportSettings};
pub use connection::QuicConnection;
pub use server::QuicServer;
pub use stats::ConnectionStats;

/// ALPN protocol identifier negotiated by Keel endpoints.
pub const ALPN: &[u8] = b"keel/1";

/// Server name presented by clients when the target is not a DNS name.
pub const FALLBACK_SERVER_NAME: &str = "keel.invalid";

const SERVER_CLOSE_REASON: &[u8] = b"server closed";

/// Callbacks for a single connection. Invoked from the transport's I/O threads.
pub trait ConnectionEvents: Send + Sync + 'static {
    /// The client finished the QUIC handshake and opened its stream.
    fn on_connected(&self) {}

    /// The writer handed a pressure-marked batch to quinn. Resume queued writes.
    fn on_writable(&self) {}

    /// Bytes arrived on the stream. `data` is only valid for the duration of the call.
    fn on_data(&self, data: &[u8]);

    /// The connection terminated. Called exactly once, and never before
    /// [`on_connected`](Self::on_connected) or after it for a failed connect.
    fn on_closed(&self, reason: &CloseReason);
}

/// Decides what to do with connections accepted by a [`QuicServer`].
pub trait AcceptHandler: Send + Sync + 'static {
    /// Called once the client opened its stream. Returning `None` refuses the connection.
    fn on_accept(&self, connection: Arc<QuicConnection>) -> Option<Arc<dyn ConnectionEvents>>;
}

/// Why a connection ended.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CloseReason {
    /// The local side closed the connection.
    Local,
    /// The peer closed the connection with an application error code.
    PeerClosed {
        /// Application error code.
        code: u64,
        /// Human-readable reason supplied by the peer.
        reason: String,
    },
    /// The peer finished its side of the stream.
    PeerFinished,
    /// No packets were received within the idle timeout.
    TimedOut,
    /// QUIC stateless reset after loss of peer transport state.
    Reset,
    /// The connection could not be established.
    ConnectFailed(String),
    /// A transport-level error occurred.
    Transport(String),
}

impl std::fmt::Display for CloseReason {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Local => f.write_str("closed locally"),
            Self::PeerClosed { code, reason } if reason.is_empty() => {
                write!(f, "closed by peer (code {code})")
            }
            Self::PeerClosed { code, reason } => {
                write!(f, "closed by peer (code {code}): {reason}")
            }
            Self::PeerFinished => f.write_str("peer finished the stream"),
            Self::Reset => f.write_str("stateless reset"),
            Self::TimedOut => f.write_str("timed out"),
            Self::ConnectFailed(reason) => write!(f, "connect failed: {reason}"),
            Self::Transport(reason) => write!(f, "transport error: {reason}"),
        }
    }
}

impl From<quinn::ConnectionError> for CloseReason {
    fn from(error: quinn::ConnectionError) -> Self {
        match error {
            quinn::ConnectionError::ApplicationClosed(close) => Self::PeerClosed {
                code: close.error_code.into_inner(),
                reason: String::from_utf8_lossy(&close.reason).into_owned(),
            },
            quinn::ConnectionError::Reset => Self::Reset,
            quinn::ConnectionError::TimedOut => Self::TimedOut,
            quinn::ConnectionError::LocallyClosed => Self::Local,
            other => Self::Transport(other.to_string()),
        }
    }
}

impl From<quinn::ReadError> for CloseReason {
    fn from(error: quinn::ReadError) -> Self {
        match error {
            quinn::ReadError::ConnectionLost(error) => error.into(),
            other => Self::Transport(other.to_string()),
        }
    }
}

impl From<quinn::WriteError> for CloseReason {
    fn from(error: quinn::WriteError) -> Self {
        match error {
            quinn::WriteError::ConnectionLost(error) => error.into(),
            other => Self::Transport(other.to_string()),
        }
    }
}

/// Errors raised synchronously when creating endpoints or connections.
#[derive(Debug, thiserror::Error)]
pub enum QuicError {
    /// The UDP socket could not be created or bound.
    #[error("failed to bind UDP socket")]
    Bind(#[source] std::io::Error),
    /// TLS or transport configuration was rejected.
    #[error("invalid QUIC configuration: {0}")]
    Config(String),
    /// The connection attempt was rejected before any packet was sent.
    #[error(transparent)]
    Connect(#[from] quinn::ConnectError),
    /// Queued writes have reached the per-connection memory budget.
    #[error("QUIC send queue is full")]
    QueueFull,
    /// The connection has already been closed.
    #[error("connection is closed")]
    Closed,
}

#[cfg(test)]
mod tests;
