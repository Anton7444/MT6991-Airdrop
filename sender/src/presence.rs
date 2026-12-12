//! Whether the devices the daemon lists are still there. The daemon keeps a
//! device on its list long after it has gone; this knocks on each one's
//! AirDrop port over AWDL and says what happened, and the app decides.
//!
//! A completed handshake is the only proof a device is there and can take a
//! file. A refusal means it is in range with AirDrop not listening; a timeout
//! or an unreachable host means the radio no longer hears it at all.

use std::collections::HashMap;
use std::io;
use std::net::{Ipv6Addr, SocketAddrV6};
use std::path::Path;
use std::time::{Duration, Instant};

use tokio::net::TcpStream;
use tokio::time::timeout;

const PORT: u16 = 8770;
const KNOCK: Duration = Duration::from_millis(1500);
const EVERY: Duration = Duration::from_millis(2000);

/// The AWDL link-local address of the device with this MAC (EUI-64).
pub fn link_local(mac: &str) -> Option<Ipv6Addr> {
    let b: Vec<u8> = mac.split([':', '-']).map(|p| u8::from_str_radix(p, 16)).collect::<Result<_, _>>().ok()?;
    let [a, b1, c, d, e, f] = b[..] else { return None };
    Some(Ipv6Addr::new(
        0xfe80,
        0,
        0,
        0,
        u16::from_be_bytes([a ^ 2, b1]),
        u16::from_be_bytes([c, 0xff]),
        u16::from_be_bytes([0xfe, d]),
        u16::from_be_bytes([e, f]),
    ))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Knock {
    Open,
    Refused,
    Timeout,
    Unreachable,
}

impl Knock {
    fn word(self) -> &'static str {
        match self {
            Knock::Open => "open",
            Knock::Refused => "refused",
            Knock::Timeout => "timeout",
            Knock::Unreachable => "unreachable",
        }
    }
}

pub fn classify(result: Result<io::Result<TcpStream>, tokio::time::error::Elapsed>) -> Knock {
    match result {
        Ok(Ok(_)) => Knock::Open,
        Ok(Err(e)) if e.kind() == io::ErrorKind::ConnectionRefused => Knock::Refused,
        Ok(Err(_)) => Knock::Unreachable,
        Err(_) => Knock::Timeout,
    }
}

async fn knock(addr: Ipv6Addr, index: u32) -> (Knock, u128) {
    let started = Instant::now();
    let result = timeout(KNOCK, TcpStream::connect(SocketAddrV6::new(addr, PORT, 0, index))).await;
    (classify(result), started.elapsed().as_millis())
}

/// Knocks on every MAC in `list` (one per line) every two seconds and prints
/// `KNOCK <mac> <open|refused|timeout|unreachable> <ms>`. Ends when the file
/// is removed, which is how the app stops it.
pub async fn run(iface: &str, list: &Path) -> Result<(), String> {
    let index = crate::scope(iface).map_err(|e| e.to_string())?;
    println!("READY");
    let mut last: HashMap<String, Knock> = HashMap::new();
    loop {
        let round = Instant::now();
        let Ok(text) = std::fs::read_to_string(list) else { return Ok(()) };
        let macs: Vec<String> = text
            .lines()
            .map(|l| l.trim().to_ascii_lowercase())
            .filter(|l| link_local(l).is_some())
            .collect();
        let knocks = macs.iter().cloned().map(|mac| {
            let addr = link_local(&mac).expect("filtered above");
            async move { let k = knock(addr, index).await; (mac, k) }
        });
        let results = futures_join(knocks.collect()).await;
        for (mac, (state, ms)) in results {
            println!("KNOCK\t{mac}\t{}\t{ms}", state.word());
            last.insert(mac, state);
        }
        last.retain(|m, _| macs.contains(m));
        if let Some(rest) = EVERY.checked_sub(round.elapsed()) {
            tokio::time::sleep(rest).await;
        }
    }
}

/// Runs the knocks side by side: one slow device must not delay the others.
async fn futures_join<F, T>(futures: Vec<F>) -> Vec<T>
where
    F: std::future::Future<Output = T> + Send + 'static,
    T: Send + 'static,
{
    let handles: Vec<_> = futures.into_iter().map(tokio::spawn).collect();
    let mut out = Vec::with_capacity(handles.len());
    for h in handles {
        if let Ok(v) = h.await {
            out.push(v);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mac_to_eui64() {
        assert_eq!(link_local("02:11:22:33:44:55"), Some("fe80::11:22ff:fe33:4455".parse().unwrap()));
        assert_eq!(link_local("a8:5b:78:01:02:03"), Some("fe80::aa5b:78ff:fe01:203".parse().unwrap()));
        assert_eq!(link_local("nonsense"), None);
        assert_eq!(link_local("01:02:03:04:05"), None);
    }

    #[tokio::test]
    async fn refused_and_open_are_told_apart() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let open = listener.local_addr().unwrap();
        let r = classify(timeout(KNOCK, TcpStream::connect(open)).await);
        assert_eq!(r, Knock::Open);
        drop(listener);
        let r = classify(timeout(KNOCK, TcpStream::connect(open)).await);
        assert_eq!(r, Knock::Refused);
    }
}
