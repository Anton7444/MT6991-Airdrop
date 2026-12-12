//! Local TLS receiver. Never opens a radio or sends to another device.
use owly_airdrop::driver::{
    sender::{Payload, Prepared, Sender},
    tls,
};
use owly_airdrop::proto::{
    archive::{
        Unpacked, Unpacker,
        compress::Compressor,
        extract::{Allowed, Limits, RelPath, Rules},
    },
    sender::{Config, Outcome},
};
use std::{fs, io::Write, net::SocketAddr, time::Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

async fn header(s: &mut (impl AsyncReadExt + Unpin), path: &str) -> usize {
    let mut bytes = Vec::new();
    while !bytes.ends_with(b"\r\n\r\n") {
        bytes.push(s.read_u8().await.unwrap());
        assert!(bytes.len() < 16384);
    }
    let text = String::from_utf8(bytes).unwrap();
    assert!(text.starts_with(&format!("POST /{path} ")), "{text}");
    text.lines()
        .find_map(|l| {
            l.to_lowercase()
                .strip_prefix("content-length: ")?
                .parse()
                .ok()
        })
        .unwrap()
}

async fn exchange(kind: Compressor, len: u64, accept: bool) {
    run_exchange(kind, len, accept, 0).await;
}

async fn run_exchange(kind: Compressor, len: u64, accept: bool, paced: u32) {
    #[allow(deprecated)]
    let _ = rustls::crypto::ring::default_provider().install_default();
    let dir = std::env::temp_dir().join(format!(
        "airdrop-test-{}-{len}-{kind:?}",
        std::process::id()
    ));
    fs::create_dir_all(&dir).unwrap();
    let display = "utf-8''木上小台龙 報全年齡.png";
    let path = dir.join("真實 '檔案'.png");
    let mut f = fs::File::create(&path).unwrap();
    f.set_len(len).unwrap();
    let pattern: Vec<_> = (0..len.min(1024 * 1024)).map(|i| (i % 251) as u8).collect();
    f.write_all(&pattern).unwrap();
    drop(f);

    let listener = tokio::net::TcpListener::bind("[::1]:0").await.unwrap();
    let SocketAddr::V6(addr) = listener.local_addr().unwrap() else {
        unreachable!()
    };
    let acceptor = tokio_rustls::TlsAcceptor::from(
        tls::server_config(&tls::Identity::generate().unwrap()).unwrap(),
    );
    let sender = Sender::new(Config::new("Test", "123456789abc")).unwrap().with_limit_mib(paced);
    let paths = vec![path.clone()];
    let start = Instant::now();
    let link = dir.join(display);
    std::os::unix::fs::symlink(&path, &link).unwrap();
    let source = fs::read_link(&link).unwrap();
    fs::remove_file(link).unwrap();
    let fd = Prepared::panel_source(&source, len, &[dir.to_str().unwrap()]).unwrap();
    let prepared = Prepared::panel_file(display, &fd, kind).unwrap();
    drop(fd);
    let wire = prepared.len();
    let client = async {
        sender
            .send_prepared(addr, &Payload::Files(paths), Some(prepared), None)
            .await
            .unwrap()
    };
    let server = async {
        let mut s = acceptor
            .accept(listener.accept().await.unwrap().0)
            .await
            .unwrap();
        let mut offer = vec![0; header(&mut s, "Ask").await];
        s.read_exact(&mut offer).await.unwrap();
        println!(
            "{kind:?} {len} bytes: local /Ask after {:?}",
            start.elapsed()
        );
        // The original descriptor must still be open at byte 0, even on a multi-GB send.
        #[cfg(target_os = "linux")]
        {
            let fd = fs::read_dir("/proc/self/fd")
                .unwrap()
                .flatten()
                .find(|e| fs::read_link(e.path()).ok().as_ref() == Some(&path))
                .unwrap();
            let pos =
                fs::read_to_string(std::path::Path::new("/proc/self/fdinfo").join(fd.file_name()))
                    .unwrap();
            assert!(pos.lines().any(|line| line == "pos:\t0"));
        }
        if !accept {
            s.write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
                .await
                .unwrap();
            return;
        }
        let ok = b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
        s.write_all(ok).await.unwrap();
        let accepted = Instant::now();
        let n = header(&mut s, "Upload").await;
        assert_eq!(wire, n as u64);
        let mut data = vec![0; 256 * 1024];
        let rules = Rules::new(
            vec![Allowed {
                path: RelPath::parse(display).unwrap(),
                is_directory: false,
            }],
            Limits::default(),
        );
        let mut unpack = Unpacker::new(kind, rules, &Limits::default(), 1 << 20);
        let mut received = 0;
        let mut remaining = n;
        while remaining > 0 {
            let chunk = remaining.min(data.len());
            s.read_exact(&mut data[..chunk]).await.unwrap();
            remaining -= chunk;
            let mut input = &data[..chunk];
            loop {
                let (used, event) = unpack.next(input).unwrap();
                input = &input[used..];
                match event {
                    Some(Unpacked::Complete) | None => break,
                    Some(Unpacked::Data(bytes)) => {
                        let prefix = pattern.len().saturating_sub(received).min(bytes.len());
                        if prefix > 0 {
                            assert_eq!(&bytes[..prefix], &pattern[received..received + prefix]);
                        }
                        assert!(bytes[prefix..].iter().all(|&v| v == 0));
                        received += bytes.len();
                    }
                    _ => {}
                }
            }
        }
        unpack.finish().unwrap();
        if paced > 0 {
            println!("{paced} MiB/s transfer took {:?}", accepted.elapsed());
            assert!(accepted.elapsed().as_millis() >= 950);
        }
        assert_eq!(received as u64, len);
        println!("verified {received} bytes in {:?}", start.elapsed());
        s.write_all(ok).await.unwrap();
    };
    let (outcome, _) = tokio::join!(client, server);
    fs::remove_dir_all(dir).unwrap();
    assert_eq!(
        outcome,
        if accept {
            Outcome::Delivered
        } else {
            Outcome::Declined
        }
    );
}

#[tokio::test]
async fn ask_precedes_payload_even_for_large_files() {
    exchange(Compressor::DvZip, 1_940_000_000, false).await;
    exchange(Compressor::Gzip, (4u64 << 30) + 123, false).await;
}

#[tokio::test]
async fn accepted_streams_round_trip() {
    for kind in [Compressor::Gzip, Compressor::DvZip] {
        for size in [0, 1, 65535, 65536, 1 << 20] {
            exchange(kind, size, true).await;
        }
    }
}

#[tokio::test]
#[ignore = "extended 1.94 GB loopback transfer"]
async fn full_size_transfer() {
    exchange(Compressor::Gzip, 1_940_000_000, true).await;
}

#[tokio::test]
async fn paced_upload_round_trip() {
    for rate in [3, 16, 24, 28] {
        run_exchange(Compressor::Gzip, u64::from(rate) << 20, true, rate).await;
    }
}
