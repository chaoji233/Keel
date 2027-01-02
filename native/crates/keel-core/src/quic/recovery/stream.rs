//! Logical stream state. Neither half borrows a physical connection between polls.

use bytes::{Buf, Bytes};
use quinn::{Connection, RecvStream, SendStream, VarInt};
use tokio::sync::mpsc;

use super::history::History;
use crate::quic::{CloseReason, ConnectionEvents, connection::Command};

pub(in crate::quic) struct Link {
    pub connection: Connection,
    pub send: SendStream,
    pub recv: RecvStream,
}

pub(in crate::quic) struct Stream {
    pub(super) received: u64,
    writer: Writer,
}

struct Writer {
    history: Option<History>,
    commands: mpsc::UnboundedReceiver<Command>,
    pending: Option<Command>,
}

impl Stream {
    pub(in crate::quic) fn new(commands: mpsc::UnboundedReceiver<Command>, enabled: bool) -> Self {
        Self {
            received: 0,
            writer: Writer {
                history: enabled.then(History::default),
                commands,
                pending: None,
            },
        }
    }

    pub(super) fn can_replay(&self, offset: u64) -> bool {
        self.writer
            .history
            .as_ref()
            .is_some_and(|h| h.contains(offset))
    }

    pub(super) async fn run(
        &mut self,
        link: &mut Link,
        offset: u64,
        events: &dyn ConnectionEvents,
    ) -> CloseReason {
        tokio::select! {
            reason = read(&link.connection, &mut link.recv, &mut self.received, events) => reason,
            reason = self.writer.run(&link.connection, &mut link.send, offset, events) => reason,
        }
    }
}

// Cumulative progress is advisory. Losing a datagram only delays reclamation.
const REPORT_INTERVAL: u64 = 64 << 10;
const READ_BATCH: usize = 16 << 10;

// Only join fragments Quinn returned in the same poll. A single packet takes
// the borrowed path, and a large fragment never grows the scratch allocation.
fn deliver(chunks: &[Bytes], scratch: &mut Vec<u8>, events: &dyn ConnectionEvents) -> usize {
    let size = chunks.iter().map(Bytes::len).sum();
    if chunks.len() == 1 || size > READ_BATCH {
        for chunk in chunks {
            events.on_data(chunk);
        }
    } else {
        scratch.clear();
        scratch.reserve(size);
        for chunk in chunks {
            scratch.extend_from_slice(chunk);
        }
        events.on_data(scratch);
    }
    size
}

async fn read(
    connection: &Connection,
    recv: &mut RecvStream,
    received: &mut u64,
    events: &dyn ConnectionEvents,
) -> CloseReason {
    let mut reported = *received;
    let mut chunks = [const { Bytes::new() }; 8];
    let mut scratch = Vec::new();
    loop {
        match recv.read_chunks(&mut chunks).await {
            Ok(Some(count)) => {
                let ready = &mut chunks[..count];
                *received += deliver(ready, &mut scratch, events) as u64;
                // Release the backing UDP buffers before waiting for more data.
                ready.fill(Bytes::new());
                if *received - reported >= REPORT_INTERVAL {
                    reported = *received;
                    let _ =
                        connection.send_datagram(Bytes::copy_from_slice(&reported.to_be_bytes()));
                }
            }
            Ok(None) => return CloseReason::PeerFinished,
            Err(error) => return error.into(),
        }
    }
}

impl Writer {
    async fn run(
        &mut self,
        connection: &Connection,
        send: &mut SendStream,
        offset: u64,
        events: &dyn ConnectionEvents,
    ) -> CloseReason {
        if let Some(history) = &mut self.history {
            let Some((left, right)) = history.resume(offset) else {
                return CloseReason::Transport("resume offset outside retained history".into());
            };
            for part in [left, right] {
                if let Err(error) = send.write_all(part).await {
                    return error.into();
                }
            }
        }
        loop {
            if self.pending.is_none() {
                tokio::select! {
                    command = self.commands.recv() => self.pending = command,
                    // A datagram error must never preempt buffered stream data or FIN.
                    Ok(bytes) = connection.read_datagram() => {
                        if let (Some(history), Ok(cursor)) = (&mut self.history, bytes.as_ref().try_into()) {
                            history.acknowledge(u64::from_be_bytes(cursor));
                        }
                        continue;
                    }
                }
            }
            match &mut self.pending {
                Some(Command::Send { bytes, notify, .. }) => {
                    // write() is cancellation safe. Commit its prefix before any
                    // other await, retaining the permit and suffix across outages.
                    while !bytes.is_empty() {
                        match send.write(bytes).await {
                            Ok(n) => {
                                if let Some(history) = &mut self.history {
                                    history.append(&bytes[..n]);
                                }
                                bytes.advance(n);
                            }
                            Err(error) => return error.into(),
                        }
                    }
                    let notify = *notify;
                    self.pending = None;
                    if notify {
                        events.on_writable();
                    }
                }
                Some(Command::Close { code, reason }) => {
                    if send.finish().is_ok() {
                        let _ =
                            tokio::time::timeout(std::time::Duration::from_secs(1), send.stopped())
                                .await;
                    }
                    connection.close(VarInt::from_u32(*code), reason.as_bytes());
                    return CloseReason::Local;
                }
                None => return CloseReason::Local,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    #[derive(Default)]
    struct Sink(Mutex<Vec<Vec<u8>>>);

    impl ConnectionEvents for Sink {
        fn on_data(&self, data: &[u8]) {
            self.0.lock().unwrap().push(data.to_vec());
        }

        fn on_closed(&self, _: &CloseReason) {}
    }

    #[test]
    fn only_coalesce_ready_fragments_within_the_copy_budget() {
        let mut scratch = Vec::new();
        let sink = Sink::default();
        let a = Bytes::from_static(b"one");
        let b = Bytes::from_static(b"two");
        let large = Bytes::from(vec![42; READ_BATCH]);
        assert_eq!(deliver(std::slice::from_ref(&a), &mut scratch, &sink), 3);
        assert_eq!(scratch.capacity(), 0);
        assert_eq!(deliver(&[a.clone(), b.clone()], &mut scratch, &sink), 6);
        let capacity = scratch.capacity();
        assert_eq!(
            deliver(&[large.clone(), a.clone()], &mut scratch, &sink),
            READ_BATCH + 3
        );
        assert_eq!(scratch.capacity(), capacity);
        assert_eq!(deliver(&[b, a], &mut scratch, &sink), 6);
        let calls = sink.0.into_inner().unwrap();
        assert_eq!(calls.len(), 5);
        assert_eq!(calls[0], b"one");
        assert_eq!(calls[1], b"onetwo");
        assert_eq!(calls[2], large);
        assert_eq!(calls[3], b"one");
        assert_eq!(calls[4], b"twoone");
    }
}
