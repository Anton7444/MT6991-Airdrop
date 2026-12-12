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
        candidates.extend(seen.iter().filter(|(a, _)| **a != found.0).map(|(&a, &(p, f))| (a, p, f)));
        for addr in neighbours(iface) {
            if addr != found.0 && !seen.contains_key(&addr) {
                candidates.push((addr, PORT, PEER_FLAGS));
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

async fn send(args: &[String]) -> Result<(), String> {
    let [dir, iface, addr, port, flags, name, peer, files @ ..] = args else { return Err(USAGE.into()) };
    if files.is_empty() {
        return Err("no files".into());
    }
    let index = scope(iface).map_err(|e| e.to_string())?;
    let found: (Ipv6Addr, u16, u32) = (
        addr.parse().map_err(|_| "bad address")?,
        port.parse().map_err(|_| "bad port")?,
        flags.parse().map_err(|_| "bad flags")?,
    );
    let sender = sender(Path::new(dir), name)?;
    let web = |f: &String| f.starts_with("http://") || f.starts_with("https://");
    let payload = if files.iter().all(web) {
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
        Payload::Files(paths) => Some(tokio::spawn(Prepared::build(paths.clone(), compressor_for(found.2)))),
        Payload::Urls(_) => None,
    };
    // A refused connection means nothing was sent, so it is safe to look again.
    let mut tries = 0;
    let mut prepared: Option<Prepared> = None;
    let outcome = loop {
        tries += 1;
        let (target, flags) = locate(&sender, iface, index, found, peer).await.ok_or("not_listening")?;
        println!("LOG\tlistening at {target} after {} ms", started.elapsed().as_millis());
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
            let mut first: Option<std::time::Instant> = None;
            let mut last = (0u64, 0u64);
            while let Some(event) = updates.recv().await {
                match event {
                    Event::Accepted => println!("ACCEPTED"),
                    Event::Progress(p) => {
                        first.get_or_insert_with(std::time::Instant::now);
                        last = (p.sent, p.total);
                        let percent = p.sent * 100 / p.total.max(1);
                        if percent != shown {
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
        // A retry after a refused connection needs the archive again.
        let attempt = match &payload {
            Payload::Files(paths) if tries > 1 && prepared.is_none() => {
                Some(Prepared::build(paths.clone(), compressor_for(flags)).await.map_err(|e| format!("prepare: {e}"))?)
            }
            _ => prepared.take(),
        };
        let result = sender.send_prepared(target, &payload, attempt, Some(events)).await;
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
        ["send", ..] => send(&args[1..]).await,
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
