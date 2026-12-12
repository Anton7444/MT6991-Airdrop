//! The sender driver: `/Discover` a receiver, then `/Ask` and `/Upload` on
//! one fresh TLS connection (HTTP-1), running a
//! [`proto::sender::Transfer`](crate::proto::sender::Transfer).
//!
//! Single-file uploads compute Content-Length from metadata and stream after acceptance.

use std::fs::File;
use std::io::{self, Read, Seek, Write};
use std::net::SocketAddrV6;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

use flate2::Compression;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpSocket, TcpStream};
use tokio::sync::mpsc;
use tokio::time::{Instant, sleep_until, timeout};
use tokio_rustls::TlsConnector;
use tokio_rustls::client::TlsStream;

use super::tls::{self, Identity};
use crate::proto::archive::compress::{Compressor, Encoder};
use crate::proto::archive::cpio::{self, Entry};
use crate::proto::archive::extract::RelPath;
use crate::proto::mdns::SUPPORTS_DVZIP;
use crate::proto::messages::{AskFile, Offer};
use crate::proto::sender::{self, Action, Config, Outcome, Receiver, ResponseReader, Transfer};

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const DISCOVER_TIMEOUT: Duration = Duration::from_secs(10);
/// A write the receiver doesn't take in this long fails the transfer, so a
/// receiver that stops reading can't hold the sender forever (SEC-10).
const WRITE_TIMEOUT: Duration = Duration::from_secs(30);
/// Socket send buffer for uploads. AWDL leaves the channel many times a
/// second; a deep buffer keeps the link busy across those gaps instead of
/// stalling on a window the kernel sized for a quiet LAN.
const SEND_BUFFER: u32 = 4 << 20;
/// How much of the archive one upload write carries.
const UPLOAD_CHUNK: usize = 256 << 10;

/// An offer and a body with an exact wire length.
pub struct Prepared {
    pub offer: Offer,
    pub compressor: Compressor,
    body: Body,
    len: u64,
}

impl Prepared {
    pub async fn build(paths: Vec<PathBuf>, compressor: Compressor) -> io::Result<Self> {
        tokio::task::spawn_blocking(move || {
            if let [path] = paths.as_slice() {
                if path.is_file() {
                    return Self::single(path, File::open(path)?, compressor);
                }
            }
            let (offer, file, len) = prepare(&paths, compressor)?;
            Ok(Self { offer, compressor, body: Body::Spool(file), len })
        }).await.map_err(io::Error::other)?
    }

    fn single(path: &Path, file: File, compressor: Compressor) -> io::Result<Self> {
        let name = path.file_name().and_then(|s| s.to_str()).ok_or_else(|| invalid("bad filename".into()))?;
        RelPath::file_name(name).map_err(|e| invalid(e.to_string()))?;
        // Retain the open descriptor so a replacement of the path cannot change the source.
        let meta = file.metadata()?;
        let size = meta.len();
        if !meta.is_file() || size > cpio::ODC_MAX_SIZE {
            return Err(invalid("file exceeds the odc size limit or is not regular".into()));
        }
        let bom_path = format!("./{name}");
        let mut root = dir_entry(".", mtime(&meta));
        root.ino = 1;
        let mut header = cpio::odc_header(&root);
        header.extend(cpio::odc_header(&file_entry(&bom_path, size, 2, mtime(&meta))));
        let trailer = cpio::odc_trailer();
        let raw = header.len() as u64 + size + trailer.len() as u64;
        let len = match compressor {
            Compressor::DvZip => raw + 4 * raw.div_ceil(65536),
            Compressor::Gzip => raw + 18 + 5 * raw.div_ceil(65535),
        };
        let offer = Offer::Files(vec![AskFile {
            name: name.into(), file_type: sender::uti(name, false).into(),
            size: Some(size), bom_path, is_directory: false,
        }]);
        let source = Read::chain(io::Cursor::new(header), file.take(size)).chain(io::Cursor::new(trailer));
        Ok(Self { offer, compressor, body: Body::Single(Box::new(source), raw, compressor), len })
    }

    /// Open once before discovery. Verify the actual descriptor even if a link changed.
    pub fn panel_source(path: &Path, expected: u64, roots: &[&str]) -> io::Result<File> {
        use std::os::fd::AsRawFd;
        if !roots.iter().any(|root| path.starts_with(root))
            || path.components().any(|c| c == std::path::Component::ParentDir) {
            return Err(invalid("outside the shared outbox".into()));
        }
        let file = File::open(path)?;
        let actual = std::fs::read_link(format!("/proc/self/fd/{}", file.as_raw_fd()))?;
        if !roots.iter().any(|root| actual.starts_with(root)) {
            return Err(invalid("outside the shared outbox".into()));
        }
        let meta = file.metadata()?;
        if !meta.is_file() || expected != meta.len() {
            return Err(invalid("shared file changed".into()));
        }
        Ok(file)
    }

    pub fn panel_file(name: &str, file: &File, compressor: Compressor) -> io::Result<Self> {
        if Path::new(name).file_name().and_then(|n| n.to_str()) != Some(name) {
            return Err(invalid("bad display name".into()));
        }
        Self::single(Path::new(name), file.try_clone()?, compressor)
    }

    pub fn len(&self) -> u64 {
        self.len
    }
}

/// DVZip when the receiver's TXT flags allow it, else gzip.
pub fn compressor_for(receiver_flags: u32) -> Compressor {
    if receiver_flags & SUPPORTS_DVZIP != 0 { Compressor::DvZip } else { Compressor::Gzip }
}

/// What to send.
#[derive(Debug, Clone)]
pub enum Payload {
    Files(Vec<PathBuf>),
    Urls(Vec<String>),
}

/// Upload progress, in bytes of the compressed body.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Progress {
    pub sent: u64,
    pub total: u64,
}

/// What a transfer reports while it runs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Event {
    /// The receiver accepted the `/Ask`. A failure after this one is the
    /// upload's.
    Accepted,
    Progress(Progress),
}

pub struct Sender {
    config: Config,
    connector: TlsConnector,
    limit_mib: u32,
}

impl Sender {
    pub fn new(config: Config) -> io::Result<Self> {
        Self::with_client_identity(config, None)
    }

    /// A sender that presents a client certificate, which Apple senders
    /// don't (TLS-3). For tests.
    #[doc(hidden)]
    pub fn with_client_identity(config: Config, identity: Option<&Identity>) -> io::Result<Self> {
        Ok(Sender {
            config,
            limit_mib: 0,
            connector: TlsConnector::from(tls::client_config(identity)?),
        })
    }

    /// Bound the upload queue and leave gaps for competing Wi-Fi traffic.
    pub fn with_limit_mib(mut self, rate: u32) -> Self {
        self.limit_mib = rate;
        self
    }

    async fn connect(&self, addr: SocketAddrV6) -> io::Result<TlsStream<TcpStream>> {
        let socket = TcpSocket::new_v6()?;
        // Best effort: a kernel cap (wmem_max) only makes it smaller.
        let _ = socket.set_send_buffer_size(match self.limit_mib { 0 => SEND_BUFFER, 1..=3 => 128 << 10, _ => 512 << 10 });
        let stream: TcpStream = timeout(CONNECT_TIMEOUT, socket.connect(addr.into()))
            .await
            .map_err(|_| io::Error::from(io::ErrorKind::TimedOut))??;
        stream.set_nodelay(true)?;
        timeout(
            CONNECT_TIMEOUT,
            self.connector.connect(tls::server_name(), stream),
        )
        .await
        .map_err(|_| io::Error::from(io::ErrorKind::TimedOut))?
    }

    /// `/Discover` on a connection of its own (DISCOVERING in §8.1).
    /// `None` if the receiver doesn't want to be listed (DISC-1).
    pub async fn discover(&self, addr: SocketAddrV6) -> io::Result<Option<Receiver>> {
        let mut tls = self.connect(addr).await?;
        let response = timeout(DISCOVER_TIMEOUT, async {
            tls.write_all(&sender::discover_request(self.config.record.as_deref())).await?;
            tls.flush().await?;
            read_response(&mut tls).await
        })
        .await
        .map_err(|_| io::Error::from(io::ErrorKind::TimedOut))??;
        let _ = tls.shutdown().await;
        Ok(sender::parse_discover_response(&response))
    }

    /// Asks the receiver at `addr` to take `payload`, and uploads it if it
    /// does. `receiver_flags` is its TXT `flags`, which decides between
    /// DVZip and gzip.
    pub async fn send(
        &self,
        addr: SocketAddrV6,
        payload: &Payload,
        receiver_flags: u32,
        events: Option<mpsc::UnboundedSender<Event>>,
    ) -> io::Result<Outcome> {
        let prepared = match payload {
            Payload::Urls(_) => None,
            Payload::Files(paths) => {
                Some(Prepared::build(paths.clone(), compressor_for(receiver_flags)).await?)
            }
        };
        self.send_prepared(addr, payload, prepared, events).await
    }

    /// [`Sender::send`] with the archive already built, so that it can be
    /// built while the receiver is still being looked for. `prepared` must
    /// be `Some` for files and `None` for links.
    pub async fn send_prepared(
        &self,
        addr: SocketAddrV6,
        payload: &Payload,
        mut prepared: Option<Prepared>,
        events: Option<mpsc::UnboundedSender<Event>>,
    ) -> io::Result<Outcome> {
        self.send_reusing(addr, payload, &mut prepared, events).await
    }

    /// A refused connection leaves the archive untouched. Once connected, consume it
    /// before emitting /Ask so the caller cannot accidentally repeat a file offer.
    pub async fn send_reusing(
        &self,
        addr: SocketAddrV6,
        payload: &Payload,
        prepared: &mut Option<Prepared>,
        events: Option<mpsc::UnboundedSender<Event>>,
    ) -> io::Result<Outcome> {
        if matches!(payload, Payload::Files(_)) && prepared.is_none() {
            return Err(invalid("a file share needs its archive".into()));
        }
        let mut tls = self.connect(addr).await?;
        let (offer, archive, compressor) = match (payload, prepared.take()) {
            (Payload::Urls(urls), _) => (Offer::Urls(urls.clone()), None, Compressor::Gzip),
            (Payload::Files(_), Some(p)) => (p.offer, Some((p.body, p.len)), p.compressor),
            (Payload::Files(_), None) => return Err(invalid("a file share needs its archive".into())),
        };
        let transfer_id = uuid_v4()?;
        let body = archive.as_ref().map(|(_, len)| (compressor, *len));
        let mut transfer = Transfer::new(&self.config, &transfer_id, &offer, body);
        let mut archive = archive;

        let mut buf = vec![0; 16 << 10];
        let mut timer: Option<Instant> = None;
        let mut eof = false;
        loop {
            while let Some(action) = transfer.poll() {
                match action {
                    Action::Transmit(bytes) => {
                        // Flushed, or tokio-rustls may hold it back.
                        if let Err(e) = write(&mut tls, &bytes).await {
                            transfer.receive_eof();
                            tracing::debug!("write failed: {e}");
                        }
                    }
                    Action::SetTimer(after) => timer = after.map(|d| Instant::now() + d),
                    Action::Accepted => {
                        if let Some(events) = &events {
                            let _ = events.send(Event::Accepted);
                        }
                    }
                    Action::SendUpload(head) => {
                        let file = archive.take().expect("a file share has an archive");
                        match upload(&mut tls, &head, file, events.as_ref(), self.limit_mib).await {
                            Ok(()) => transfer.upload_sent(),
                            Err(e) => {
                                // The receiver may have refused and closed;
                                // its response, if any, says why.
                                tracing::debug!("upload write failed: {e}");
                                transfer.upload_sent();
                            }
                        }
                    }
                    Action::Done(outcome) => {
                        let _ = tls.shutdown().await;
                        return Ok(outcome);
                    }
                }
            }
            tokio::select! {
                read = tls.read(&mut buf), if !eof => match read {
                    Ok(0) | Err(_) => {
                        eof = true;
                        transfer.receive_eof();
                    }
                    Ok(n) => transfer.receive(&buf[..n]),
                },
                () = sleep_until(timer.unwrap_or_else(Instant::now)), if timer.is_some() => {
                    timer = None;
                    transfer.timeout();
                }
            }
        }
    }
}

async fn read_response<S: AsyncReadExt + Unpin>(stream: &mut S) -> io::Result<sender::Response> {
    let mut reader = ResponseReader::new();
    let mut buf = vec![0; 16 << 10];
    loop {
        let n = stream.read(&mut buf).await?;
        let result = if n == 0 {
            reader.receive_eof().map(Some)
        } else {
            reader.receive(&buf[..n])
        };
        match result {
            Ok(Some(response)) => return Ok(response),
            Ok(None) => {}
            Err(e) => return Err(io::Error::new(io::ErrorKind::InvalidData, e)),
        }
    }
}

enum Body {
    Spool(File),
    Single(Box<dyn Read + Send>, u64, Compressor),
}

impl Body {
    // Run only after /Ask is accepted. A bounded queue lets disk reads overlap TLS writes.
    fn produce(self, tx: mpsc::Sender<Vec<u8>>) -> io::Result<()> {
        let mut out = Vec::with_capacity(UPLOAD_CHUNK + 128);
        let send = |bytes| tx.blocking_send(bytes).map_err(|_| io::ErrorKind::BrokenPipe);
        match self {
            Body::Spool(mut file) => loop {
                out.resize(UPLOAD_CHUNK, 0);
                let n = file.read(&mut out)?;
                if n == 0 { break }
                out.truncate(n);
                send(out)?;
                out = Vec::new();
            },
            Body::Single(mut input, mut left, kind) => {
                let gzip = kind == Compressor::Gzip;
                let mut crc = flate2::Crc::new();
                if gzip { out.extend([31, 139, 8, 0, 0, 0, 0, 0, 0, 255]); }
                while left > 0 {
                    let n = left.min(if gzip { 65535 } else { 65536 }) as usize;
                    left -= n as u64;
                    if gzip {
                        // RFC 1951 stored block, including BFINAL, LEN and NLEN.
                        out.push(u8::from(left == 0));
                        out.extend((n as u16).to_le_bytes());
                        out.extend((!(n as u16)).to_le_bytes());
                    } else {
                        // DVZ-1 stored chunk: the high bit marks uncompressed bytes.
                        out.extend((0x8000_0000 | n as u32).to_be_bytes());
                    }
                    let start = out.len();
                    out.resize(start + n, 0);
                    input.read_exact(&mut out[start..])?;
                    if gzip {
                        crc.update(&out[start..]);
                        if left == 0 {
                            out.extend(crc.sum().to_le_bytes());
                            out.extend(crc.amount().to_le_bytes());
                        }
                    }
                    if out.len() >= UPLOAD_CHUNK || left == 0 {
                        send(out)?;
                        out = Vec::with_capacity(UPLOAD_CHUNK + 128);
                    }
                }
            }
        }
        Ok(())
    }
}

async fn upload<S: AsyncWriteExt + Unpin>(
    stream: &mut S,
    head: &[u8],
    (body, total): (Body, u64),
    events: Option<&mpsc::UnboundedSender<Event>>,
    limit_mib: u32,
) -> io::Result<()> {
    write(stream, head).await?;
    let (tx, mut rx) = mpsc::channel(2);
    let reader = tokio::task::spawn_blocking(move || body.produce(tx));
    let mut sent = 0;
    let mut wake_delay = Duration::ZERO;
    while let Some(chunk) = rx.recv().await {
        if limit_mib > 0 {
            // Pace only after acceptance. Never catch up with a burst after a stall.
            let rate = f64::from(limit_mib) * 1048576.0;
            for part in chunk.chunks(if limit_mib <= 3 { 32 << 10 } else { chunk.len().max(1) }) {
                let interval = Duration::from_secs_f64(part.len() as f64 / rate);
                let deadline = tokio::time::Instant::now() + interval.saturating_sub(wake_delay);
                write(stream, part).await?;
                if deadline > tokio::time::Instant::now() {
                    tokio::time::sleep_until(deadline).await;
                    // Compensate for timer rounding only, never a blocked socket.
                    wake_delay = deadline.elapsed().min(Duration::from_millis(2));
                } else {
                    wake_delay = Duration::ZERO;
                }
            }
        } else {
            write(stream, &chunk).await?;
        }
        sent += chunk.len() as u64;
        if let Some(events) = events {
            let _ = events.send(Event::Progress(Progress { sent, total }));
        }
    }
    reader.await.map_err(io::Error::other)??;
    if sent != total { return Err(io::ErrorKind::UnexpectedEof.into()) }
    Ok(())
}

/// Writes and flushes `bytes`, failing if the receiver stalls.
async fn write<S: AsyncWriteExt + Unpin>(stream: &mut S, bytes: &[u8]) -> io::Result<()> {
    let written = async {
        stream.write_all(bytes).await?;
        stream.flush().await
    };
    timeout(WRITE_TIMEOUT, written)
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "the receiver stopped reading"))?
}

/// A fresh transfer ID: an uppercase UUID v4 (§6.4).
fn uuid_v4() -> io::Result<String> {
    let mut b = [0u8; 16];
    getrandom::fill(&mut b).map_err(|e| io::Error::other(e.to_string()))?;
    b[6] = b[6] & 0x0f | 0x40;
    b[8] = b[8] & 0x3f | 0x80;
    let hex: String = b.iter().map(|x| format!("{x:02X}")).collect();
    Ok(format!(
        "{}-{}-{}-{}-{}",
        &hex[..8],
        &hex[8..12],
        &hex[12..16],
        &hex[16..20],
        &hex[20..]
    ))
}

/// Builds the `/Ask` offer for `paths` and compresses their archive into a
/// temporary file, returning it rewound with its length.
pub fn prepare(paths: &[PathBuf], compressor: Compressor) -> io::Result<(Offer, File, u64)> {
    let mut items = Vec::with_capacity(paths.len());
    let mut names = std::collections::HashSet::with_capacity(paths.len());
    for path in paths {
        let name = path
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| invalid(format!("{} has no UTF-8 file name", path.display())))?;
        RelPath::file_name(name).map_err(|e| invalid(e.to_string()))?;
        if !names.insert(name) {
            return Err(invalid(format!("two items are called {name}")));
        }
        items.push((name.to_string(), path.clone()));
    }
    if items.is_empty() {
        return Err(invalid("nothing to send".into()));
    }

    let mut spool = tempfile::tempfile()?;
    let mut writer = ArchiveWriter {
        encoder: Encoder::new(compressor, Compression::none()),
        out: io::BufWriter::new(&mut spool),
        ino: 1,
    };
    // UP-2a: the root entry first.
    writer.entry(
        &dir_entry(".", mtime(&std::fs::metadata(&items[0].1)?)),
        None,
    )?;
    let mut files = Vec::new();
    for (name, path) in &items {
        let meta = std::fs::metadata(path)?;
        let size = if meta.is_dir() {
            writer.tree(path, &format!("./{name}"))?
        } else if meta.is_file() {
            writer.file(path, &format!("./{name}"), &meta)?;
            meta.len()
        } else {
            return Err(invalid(format!(
                "{} isn't a file or directory",
                path.display()
            )));
        };
        files.push(AskFile {
            name: name.clone(),
            file_type: sender::uti(name, meta.is_dir()).into(),
            size: Some(size),
            bom_path: format!("./{name}"),
            is_directory: meta.is_dir(),
        });
    }
    writer.finish()?;
    let len = spool.stream_position()?;
    spool.rewind()?;
    Ok((Offer::Files(files), spool, len))
}

fn invalid(message: String) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidInput, message)
}

fn mtime(meta: &std::fs::Metadata) -> u64 {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(SystemTime::UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs())
}

/// The owner a Mac's archives carry; receivers ignore it.
const UID: u32 = 501;
const GID: u32 = 20;

/// UP-2: entries for an odc archive.
pub fn file_entry(name: &str, size: u64, ino: u32, mtime: u64) -> Entry {
    Entry {
        name: name.into(),
        mode: cpio::MODE_FILE | 0o644,
        size,
        nlink: 1,
        ino,
        uid: UID,
        gid: GID,
        mtime,
    }
}

pub fn dir_entry(name: &str, mtime: u64) -> Entry {
    Entry {
        name: name.into(),
        mode: cpio::MODE_DIR | 0o755,
        size: 0,
        nlink: 2,
        ino: 0,
        uid: UID,
        gid: GID,
        mtime,
    }
}

struct ArchiveWriter<W: Write> {
    encoder: Encoder,
    out: W,
    ino: u32,
}

impl<W: Write> ArchiveWriter<W> {
    fn entry(&mut self, entry: &Entry, data: Option<&mut dyn Read>) -> io::Result<()> {
        let mut entry = entry.clone();
        entry.ino = self.ino;
        self.ino += 1;
        let header = self.encoder.write(&cpio::odc_header(&entry));
        self.out.write_all(&header)?;
        if let Some(data) = data {
            let mut left = entry.size;
            let mut buf = vec![0; 64 << 10];
            while left > 0 {
                let n = data.read(&mut buf[..(left as usize).min(64 << 10)])?;
                if n == 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::UnexpectedEof,
                        "file shrank while sending",
                    ));
                }
                left -= n as u64;
                let compressed = self.encoder.write(&buf[..n]);
                self.out.write_all(&compressed)?;
            }
        }
        Ok(())
    }

    fn file(&mut self, path: &Path, name: &str, meta: &std::fs::Metadata) -> io::Result<()> {
        if meta.len() > cpio::ODC_MAX_SIZE {
            return Err(invalid(format!(
                "{} is too large for an archive",
                path.display()
            )));
        }
        let mut file = File::open(path)?;
        self.entry(
            &file_entry(name, meta.len(), 0, mtime(meta)),
            Some(&mut file),
        )
    }

    /// A directory and everything under it, in name order. Symlinks and
    /// special files are left out. Returns the total file size.
    fn tree(&mut self, path: &Path, name: &str) -> io::Result<u64> {
        self.entry(&dir_entry(name, mtime(&std::fs::metadata(path)?)), None)?;
        let mut children: Vec<_> = std::fs::read_dir(path)?.collect::<Result<_, _>>()?;
        children.sort_by_key(|c| c.file_name());
        let mut total = 0;
        for child in children {
            let Some(child_name) = child.file_name().to_str().map(String::from) else {
                continue;
            };
            if RelPath::file_name(&child_name).is_err() {
                continue;
            }
            let meta = std::fs::symlink_metadata(child.path())?;
            let child_path = format!("{name}/{child_name}");
            if meta.is_dir() {
                total += self.tree(&child.path(), &child_path)?;
            } else if meta.is_file() {
                self.file(&child.path(), &child_path, &meta)?;
                total += meta.len();
            }
        }
        Ok(total)
    }

    fn finish(mut self) -> io::Result<()> {
        let trailer = self.encoder.write(&cpio::odc_trailer());
        self.out.write_all(&trailer)?;
        self.out.write_all(&self.encoder.finish())?;
        self.out.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    // spec: SEC-10
    #[tokio::test(start_paused = true)]
    async fn a_receiver_that_stops_reading_fails_the_upload() {
        // A pipe nobody reads: the write fills it, then waits.
        let (mut ours, _theirs) = tokio::io::duplex(1024);
        let started = Instant::now();
        let e = write(&mut ours, &[0; 4096]).await.unwrap_err();
        assert_eq!(e.kind(), io::ErrorKind::TimedOut);
        assert_eq!(started.elapsed(), WRITE_TIMEOUT);
    }
}
