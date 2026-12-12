//! airid: sends files over AirDrop with an Apple ID identity, on an AWDL
//! interface that another daemon already keeps up.
//!
//! Output is tab-separated lines, read by the app.

mod contacts;
mod identity;
mod presence;
mod proxy;

use std::collections::{HashMap, HashSet};
use std::io::{self, BufRead};
use std::net::{Ipv6Addr, SocketAddrV6};
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::Duration;

use owly_airdrop::driver::mdns::Mdns;
use owly_airdrop::driver::sender::{Event, Payload, Prepared, Sender, compressor_for};
use owly_airdrop::proto::mdns::{BrowseEvent, SUPPORTS_DVZIP, service_id};
use owly_airdrop::proto::sender::{Config, Outcome};

const PORT: u16 = 8770;
/// For a peer found without mDNS, so without TXT flags.
const PEER_FLAGS: u32 = 0x089 | SUPPORTS_DVZIP;

/// How long a send waits for the receiver to start listening again.
const REACH: Duration = Duration::from_secs(40);

const USAGE: &str = "usage:
  airid import CERT.pem KEY.pem RECORD.cms OUTDIR   (password on stdin)
  airid hashes IDENTITY
  airid find IDENTITY IFACE SECONDS NAME
  airid send IDENTITY IFACE ADDR PORT FLAGS NAME PEERNAME FILE-or-URL...
  airid contacts VCARD OUTFILE CODE,CODE
  airid proxy IDENTITY IFACE PORT contacts|everyone CONTACTFILE
  airid presence IFACE MACFILE";

fn clean(s: &str) -> String {
    s.chars().map(|c| if c.is_control() { ' ' } else { c }).collect()
}

pub(crate) fn scope(iface: &str) -> io::Result<u32> {
    let name = std::ffi::CString::new(iface)?;
    // SAFETY: a NUL-terminated string that outlives the call.
    match unsafe { libc::if_nametoindex(name.as_ptr()) } {
        0 => Err(io::Error::other("no_iface")),
        n => Ok(n),
    }
}

fn sender(dir: &Path, name: &str) -> Result<Sender, String> {
    let (identity, record) = identity::load(dir)?;
    let mut random = [0u8; 6];
    getrandom::fill(&mut random).map_err(|e| e.to_string())?;
    let mut config = Config::new(name, service_id(random));
    config.record = Some(record);
    Sender::with_client_identity(config, Some(&identity)).map_err(|e| e.to_string())
}

/// IPv6 neighbours on the interface: AWDL peers whose mDNS didn't reach us.
fn neighbours(iface: &str) -> Vec<Ipv6Addr> {
    let out = std::process::Command::new("ip").args(["-6", "neigh", "show", "dev", iface]).output();
    let Ok(out) = out else { return Vec::new() };
    String::from_utf8_lossy(&out.stdout)
        .lines()
        .filter(|l| l.contains("lladdr"))
        .filter_map(|l| l.split_whitespace().next()?.parse::<Ipv6Addr>().ok())
        .filter(|a| a.segments()[0] & 0xffc0 == 0xfe80)
        .collect()
}

async fn find(dir: &Path, iface: &str, seconds: u64, name: &str) -> Result<(), String> {
    let index = scope(iface).map_err(|e| e.to_string())?;
    let sender = std::sync::Arc::new(sender(dir, name)?);
    let mut browse = Mdns::new(index).browse().await.map_err(|e| format!("mdns: {e}"))?;
    let deadline = tokio::time::Instant::now() + Duration::from_secs(seconds);
    let (tx, mut results) = tokio::sync::mpsc::unbounded_channel();
    let mut busy: HashSet<Ipv6Addr> = HashSet::new();
    let mut listed: HashSet<Ipv6Addr> = HashSet::new();
    let mut tick = tokio::time::interval(Duration::from_secs(1));
    let ask = |addr: Ipv6Addr, port: u16, flags: u32, busy: &mut HashSet<Ipv6Addr>| {
        if busy.insert(addr) {
            let (sender, tx) = (sender.clone(), tx.clone());
            tokio::spawn(async move {
                let result = sender.discover(SocketAddrV6::new(addr, port, 0, index)).await;
                let _ = tx.send((addr, port, flags, result));
            });
        }
    };
    loop {
        tokio::select! {
            () = tokio::time::sleep_until(deadline) => return Ok(()),
            Some(event) = browse.events.recv() => {
                if let BrowseEvent::Found(f) = event {
                    if !listed.contains(&f.addr) {
                        ask(f.addr, f.port, f.flags, &mut busy);
                    }
                }
            }
            _ = tick.tick() => {
                for addr in neighbours(iface) {
                    if !listed.contains(&addr) {
                        ask(addr, PORT, PEER_FLAGS, &mut busy);
                    }
                }
            }
            Some((addr, port, flags, result)) = results.recv() => {
                busy.remove(&addr);
                match result {
                    Ok(Some(r)) => {
                        listed.insert(addr);
                        println!("PEER\t{addr}\t{port}\t{flags}\t{}", clean(&r.computer_name));
                    }
                    Ok(None) => println!("LOG\t{addr}: answered, but does not list us"),
                    Err(e) => println!("LOG\t{addr}: {}", clean(&e.to_string())),
                }
            }
        }
    }
}

/// The address a receiver is listening on right now. A phone stops listening
/// between the search and the send, and may come back on another port or
/// address, so ask the one found first and anything else with the same name
/// until one answers `/Discover`.
async fn locate(
    sender: &Sender,
    iface: &str,
    index: u32,
    found: (Ipv6Addr, u16, u32),
    peer: &str,
    exact: bool,
) -> Option<(SocketAddrV6, u32)> {
    let mut browse = Mdns::new(index).browse().await.ok();
    let mut seen: HashMap<Ipv6Addr, (u16, u32)> = HashMap::new();
    let deadline = tokio::time::Instant::now() + REACH;
    let mut waiting = false;
    while tokio::time::Instant::now() < deadline {
        if let Some(browse) = &mut browse {
            while let Ok(event) = browse.events.try_recv() {
                if let BrowseEvent::Found(f) = event {
                    seen.insert(f.addr, (f.port, f.flags));
                }
            }
        }
        let first = seen.get(&found.0).map_or(found, |&(port, flags)| (found.0, port, flags));
        let mut candidates = vec![first];
        if !exact {
            candidates.extend(seen.iter().filter(|(a, _)| **a != found.0).map(|(&a, &(p, f))| (a, p, f)));
            for addr in neighbours(iface) {
                if addr != found.0 && !seen.contains_key(&addr) {
                    candidates.push((addr, PORT, PEER_FLAGS));
                }
            }
        }
        for (addr, port, flags) in candidates {
            let target = SocketAddrV6::new(addr, port, 0, index);
            match tokio::time::timeout(Duration::from_secs(5), sender.discover(target)).await {
                Ok(Ok(Some(r))) if addr == found.0 || clean(&r.computer_name) == peer => {
                    return Some((target, flags));
                }
                Ok(Err(e)) => println!("LOG\t{target}: {}", clean(&e.to_string())),
                _ => {}
            }
        }
        if !waiting {
            waiting = true;
            println!("LOG\twaiting for {} to listen", clean(peer));
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
    None
}

const PANEL_ROOTS: &[&str] = &[
    "/data/media/0", "/data/user/0/com.coloros.oshare/cache/owly-send",
    "/data/data/com.coloros.oshare/cache/owly-send", "/data/user/0/com.owly.android/cache/outgoing",
];

fn panel_source(args: &[String], roots: &[&str]) -> Result<(String, std::fs::File), String> {
    use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
    let [size, display, source] = args else { return Err("bad panel arguments".into()) };
    let decode = |s: &str| URL_SAFE_NO_PAD.decode(s).ok()
        .and_then(|b| String::from_utf8(b).ok()).ok_or("bad panel encoding");
    let path = decode(source)?;
    let name = decode(display)?;
    let size = size.parse().map_err(|_| "bad panel size")?;
    let file = Prepared::panel_source(Path::new(&path), size, roots).map_err(|e| match e.kind() {
        // Only this marker permits the existing daemon to take over, before any /Ask.
        io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied => "panel_open_failed".to_owned(),
        _ => format!("source: {e}"),
    })?;
    Ok((name, file))
}

async fn send(args: &[String], public: bool, limit_mib: u32) -> Result<(), String> {
    let [dir, iface, addr, port, flags, name, peer, files @ ..] = args else { return Err(USAGE.into()) };
    if files.is_empty() {
        return Err("no files".into());
    }
    let index = scope(iface).map_err(|e| e.to_string())?;
    let found: (Ipv6Addr, u16, u32) = (
        if public { presence::link_local(addr).ok_or("bad MAC")? } else { addr.parse().map_err(|_| "bad address")? },
        port.parse().map_err(|_| "bad port")?,
        flags.parse().map_err(|_| "bad flags")?,
    );
    let panel = if public { Some(panel_source(files, PANEL_ROOTS)?) } else { None };
    let sender = if public {
        let mut random = [0; 6];
        getrandom::fill(&mut random).map_err(|e| e.to_string())?;
        Sender::new(Config::new(name, service_id(random))).map_err(|e| e.to_string())?.with_limit_mib(limit_mib)
    } else {
        sender(Path::new(dir), name)?
    };
    let web = |f: &String| f.starts_with("http://") || f.starts_with("https://");
    let payload = if let Some((display, _)) = &panel {
        Payload::Files(vec![PathBuf::from(display)])
    } else if files.iter().all(web) {
        Payload::Urls(files.to_vec())
    } else {
        Payload::Files(files.iter().map(PathBuf::from).collect())
    };
    // Build the archive while the receiver is looked for: both take seconds,
    // and neither needs the other. The receiver's flags only pick DVZip or
    // gzip; a guess from the search is right nearly always, and a wrong one
    // is rebuilt below.
    let started = std::time::Instant::now();
    let mut building = match &payload {
        Payload::Files(_) if public => None,
        Payload::Files(paths) => Some(tokio::spawn(Prepared::build(paths.clone(), compressor_for(found.2)))),
        Payload::Urls(_) => None,
    };
    // A refused connection means nothing was sent, so it is safe to look again.
    let mut tries = 0;
    let mut prepared: Option<Prepared> = None;
    let outcome = loop {
        tries += 1;
        let (target, flags) = locate(&sender, iface, index, found, peer, public).await.ok_or("not_listening")?;
        println!("LOG\tlistening at {target} after {} ms", started.elapsed().as_millis());
        if let Some((display, file)) = &panel && prepared.as_ref().is_none_or(|p| p.compressor != compressor_for(flags)) {
            prepared = Some(Prepared::panel_file(display, file, compressor_for(flags))
                .map_err(|e| format!("prepare: {e}"))?);
        }
        if let Some(task) = building.take() {
            let built = task.await.map_err(|e| e.to_string())?.map_err(|e| format!("prepare: {e}"))?;
            println!("LOG\tarchive {} bytes ready after {} ms", built.len(), started.elapsed().as_millis());
            prepared = Some(built);
        }
        if let (Payload::Files(paths), Some(p)) = (&payload, &prepared) {
            if p.compressor != compressor_for(flags) {
                println!("LOG\treceiver flags changed; rebuilding the archive");
                prepared = Some(Prepared::build(paths.clone(), compressor_for(flags)).await.map_err(|e| format!("prepare: {e}"))?);
            }
        }
        let (events, mut updates) = tokio::sync::mpsc::unbounded_channel();
        let printer = tokio::spawn(async move {
            let mut shown = 0;
            let mut last_report = std::time::Instant::now();
            let mut first: Option<std::time::Instant> = None;
            let mut last = (0u64, 0u64);
            while let Some(event) = updates.recv().await {
                match event {
                    Event::Accepted => println!("ACCEPTED"),
                    Event::Progress(p) => {
                        first.get_or_insert_with(std::time::Instant::now);
                        last = (p.sent, p.total);
                        let percent = p.sent * 100 / p.total.max(1);
                        // A single percent of a large file can take longer than the app's stall timer.
                        if percent != shown || last_report.elapsed() >= Duration::from_millis(500) {
                            last_report = std::time::Instant::now();
                            shown = percent;
                            println!("PROGRESS\t{}\t{}", p.sent, p.total);
                        }
                    }
                }
            }
            if let Some(first) = first {
                let ms = first.elapsed().as_millis().max(1) as u64;
                println!("LOG\tuploaded {} of {} bytes in {ms} ms ({} KB/s)", last.0, last.1, last.0 / ms);
            }
        });
        let result = sender.send_reusing(target, &payload, &mut prepared, Some(events)).await;
        let _ = printer.await;
        match result {
            Ok(outcome) => break outcome,
            Err(e) if e.kind() == io::ErrorKind::ConnectionRefused && tries < 3 => {
                println!("LOG\t{target}: refused, looking again");
            }
            Err(e) => return Err(e.to_string()),
        }
    };
    match outcome {
        Outcome::Delivered => println!("RESULT\tdelivered"),
        Outcome::Declined => println!("RESULT\tdeclined"),
        Outcome::Failed(reason) => println!("RESULT\tfailed: {}", clean(&reason.to_string())),
    }
    Ok(())
}

async fn run(args: Vec<String>) -> Result<(), String> {
    let strs: Vec<&str> = args.iter().map(String::as_str).collect();
    match strs.as_slice() {
        ["import", cert, key, record, out] => {
            let mut password = String::new();
            io::stdin().lock().read_line(&mut password).map_err(|e| e.to_string())?;
            let password = password.trim_end_matches(['\r', '\n']);
            let done = identity::import(cert.as_ref(), key.as_ref(), record.as_ref(), password, out.as_ref())?;
            println!("OK\t{}", done.not_after_unix);
            Ok(())
        }
        ["hashes", dir] => {
            let (_, record) = identity::load(Path::new(dir))?;
            println!("BLE\t{}", identity::ble_hashes(&record));
            Ok(())
        }
        ["find", dir, iface, seconds, name] => {
            find(Path::new(dir), iface, seconds.parse().map_err(|_| "bad seconds")?, name).await
        }
        ["send", ..] => send(&args[1..], false, 0).await,
        ["send-public", ..] => send(&args[1..], true, 0).await,
        ["send-public-paced", rate, ..] => {
            let limit = rate.parse::<u32>().map_err(|_| "invalid upload rate")?;
            if !matches!(limit, 3 | 16 | 24 | 28) { return Err("invalid upload rate".into()); }
            send(&args[2..], true, limit).await
        }
        ["contacts", vcard, out, codes] => {
            let text = std::fs::read(vcard).map_err(|_| "bad_vcard")?;
            let codes: Vec<&str> = codes.split(',').filter(|c| !c.is_empty()).collect();
            let (cards, hashes) = contacts::hashes(&String::from_utf8_lossy(&text), &codes);
            if hashes.is_empty() {
                return Err("bad_vcard".into());
            }
            let lines: Vec<String> = hashes.into_iter().collect();
            std::fs::write(out, lines.join("\n")).map_err(|_| "write_failed")?;
            println!("OK\t{cards}");
            Ok(())
        }
        ["presence", iface, list] => presence::run(iface, Path::new(list)).await,
        ["proxy", dir, iface, port, mode, contacts] => {
            proxy::run(
                Path::new(dir),
                iface,
                port.parse().map_err(|_| "bad port")?,
                *mode == "contacts",
                Path::new(contacts),
            )
            .await
        }
        _ => Err(USAGE.into()),
    }
}

#[tokio::main]
async fn main() -> ExitCode {
    #[allow(deprecated)]
    let _ = rustls::crypto::ring::default_provider().install_default();
    match run(std::env::args().skip(1).collect()).await {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            println!("ERR\t{}", clean(&e));
            ExitCode::FAILURE
        }
    }
}

#[cfg(test)]
mod transfer_tests {
    use super::*;

    #[test]
    fn panel_opens_original_without_private_link() {
        use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD as b64};
        use std::fs;
        let dir = std::env::temp_dir().join(format!("panel-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let roots = &[dir.to_str().unwrap()];
        let name = "utf-8''木上小台龙 報全年齡.png";
        let link = dir.join(name);
        let source = dir.join("真實 '檔案'.png");
        fs::write(&source, b"abcd").unwrap();
        std::os::unix::fs::symlink(&source, &link).unwrap();
        let args = |p: &Path| ["4".to_owned(), b64.encode(name), b64.encode(p.to_str().unwrap())];
        fs::remove_file(&link).unwrap();
        assert_eq!(panel_source(&args(&link), roots).unwrap_err(), "panel_open_failed");
        assert!(panel_source(&args(&source), PANEL_ROOTS).is_err());
        std::os::unix::fs::symlink("/etc/hosts", &link).unwrap();
        assert_eq!(panel_source(&args(&link), roots).unwrap_err(), "source: outside the shared outbox");
        let mut wrong = args(&source);
        wrong[0] = "5".into();
        assert_eq!(panel_source(&wrong, roots).unwrap_err(), "source: shared file changed");
        let (display, file) = panel_source(&args(&source), roots).unwrap();
        fs::remove_dir_all(dir).unwrap();
        assert_eq!(display, name);
        assert!(Prepared::panel_file(&display, &file, compressor_for(0)).is_ok());
    }

    #[tokio::test]
    async fn refused_connection_keeps_the_prepared_archive() {
        #[allow(deprecated)]
        let _ = rustls::crypto::ring::default_provider().install_default();
        let config = Config::new("Test", "0123456789ab");
        assert_eq!(config.ask_timeout, Duration::from_secs(120));
        let sender = Sender::new(config).unwrap();
        // A bound, non-listening socket reserves the port and refuses the connection.
        let socket = tokio::net::TcpSocket::new_v6().unwrap();
        socket.bind("[::1]:0".parse().unwrap()).unwrap();
        let std::net::SocketAddr::V6(addr) = socket.local_addr().unwrap() else { unreachable!() };
        let files = vec![PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("Cargo.toml")];
        let mut archive = Some(Prepared::build(files.clone(), compressor_for(0)).await.unwrap());
        let size = archive.as_ref().unwrap().len();
        let payload = Payload::Files(files);
        for _ in 0..2 {
            let result = sender.send_reusing(addr, &payload, &mut archive, None).await;
            assert_eq!(result.unwrap_err().kind(), io::ErrorKind::ConnectionRefused);
            assert_eq!(archive.as_ref().unwrap().len(), size);
        }
    }
}
