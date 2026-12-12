//! Turns what airdrop-keychain-extractor takes from a Mac into DER files, and
//! reads them back.

use std::fs;
use std::io::{self, Write};
use std::path::Path;

use aes::cipher::{BlockDecryptMut, KeyIvInit, block_padding::Pkcs7};
use base64::Engine;
use md5::{Digest, Md5};
use owly_airdrop::driver::tls::Identity;
use rsa::pkcs1::DecodeRsaPrivateKey;
use rsa::pkcs8::{DecodePrivateKey, EncodePrivateKey, EncodePublicKey};
use rsa::RsaPrivateKey;
use x509_cert::Certificate;
use x509_cert::der::{Decode, Encode};

const CERT: &str = "certificate.der";
const INTERMEDIATE: &str = "intermediate.der";
const KEY: &str = "key.pk8.der";
const RECORD: &str = "validation_record.cms";

/// Errors are short codes the app translates.
type Res<T> = Result<T, &'static str>;

fn pem_blocks(text: &str, label: &str) -> Vec<(Vec<(String, String)>, Vec<u8>)> {
    let begin = format!("-----BEGIN {label}-----");
    let end = format!("-----END {label}-----");
    let mut out = Vec::new();
    let mut rest = text;
    while let Some(at) = rest.find(&begin) {
        rest = &rest[at + begin.len()..];
        let Some(stop) = rest.find(&end) else { break };
        let mut headers = Vec::new();
        let mut body = String::new();
        for line in rest[..stop].lines().map(str::trim).filter(|l| !l.is_empty()) {
            match line.split_once(':') {
                Some((k, v)) => headers.push((k.to_string(), v.trim().to_string())),
                None => body.push_str(line),
            }
        }
        if let Ok(der) = base64::engine::general_purpose::STANDARD.decode(body) {
            out.push((headers, der));
        }
        rest = &rest[stop + end.len()..];
    }
    out
}

/// OpenSSL's traditional encryption: EVP_BytesToKey with one round of MD5.
fn decrypt_traditional(dek_info: &str, data: &[u8], password: &str) -> Res<Vec<u8>> {
    let (cipher, iv_hex) = dek_info.split_once(',').ok_or("key_format")?;
    let iv: Vec<u8> = (0..iv_hex.len() / 2)
        .map(|i| u8::from_str_radix(iv_hex.get(i * 2..i * 2 + 2).unwrap_or("zz"), 16))
        .collect::<Result<_, _>>()
        .map_err(|_| "key_format")?;
    let key_len = match cipher {
        "AES-128-CBC" => 16,
        "AES-192-CBC" | "DES-EDE3-CBC" => 24,
        "AES-256-CBC" => 32,
        _ => return Err("key_format"),
    };
    let salt = iv.get(..8).ok_or("key_format")?;
    let mut key = Vec::new();
    let mut last: Vec<u8> = Vec::new();
    while key.len() < key_len {
        let mut h = Md5::new();
        h.update(&last);
        h.update(password.as_bytes());
        h.update(salt);
        last = h.finalize().to_vec();
        key.extend_from_slice(&last);
    }
    key.truncate(key_len);
    macro_rules! run {
        ($c:ty) => {
            cbc::Decryptor::<$c>::new_from_slices(&key, &iv)
                .map_err(|_| "key_format")?
                .decrypt_padded_vec_mut::<Pkcs7>(data)
                .map_err(|_| "wrong_password")
        };
    }
    match cipher {
        "AES-128-CBC" => run!(aes::Aes128),
        "AES-192-CBC" => run!(aes::Aes192),
        "AES-256-CBC" => run!(aes::Aes256),
        _ => run!(des::TdesEde3),
    }
}

fn read_key(text: &str, password: &str) -> Res<RsaPrivateKey> {
    if let Some((headers, der)) = pem_blocks(text, "RSA PRIVATE KEY").into_iter().next() {
        let dek = headers.iter().find(|(k, _)| k == "DEK-Info");
        return match dek {
            None => RsaPrivateKey::from_pkcs1_der(&der).map_err(|_| "key_format"),
            Some(_) if password.is_empty() => Err("need_password"),
            Some((_, info)) => {
                let plain = decrypt_traditional(info, &der, password)?;
                RsaPrivateKey::from_pkcs1_der(&plain).map_err(|_| "wrong_password")
            }
        };
    }
    if let Some((_, der)) = pem_blocks(text, "ENCRYPTED PRIVATE KEY").into_iter().next() {
        if password.is_empty() {
            return Err("need_password");
        }
        return RsaPrivateKey::from_pkcs8_encrypted_der(&der, password).map_err(|_| "wrong_password");
    }
    if let Some((_, der)) = pem_blocks(text, "PRIVATE KEY").into_iter().next() {
        return RsaPrivateKey::from_pkcs8_der(&der).map_err(|_| "key_format");
    }
    Err("key_format")
}

pub struct Imported {
    pub not_after_unix: u64,
}

pub fn import(cert: &Path, key: &Path, record: &Path, password: &str, out: &Path) -> Res<Imported> {
    let cert_text = fs::read_to_string(cert).map_err(|_| "bad_certificate")?;
    let ders: Vec<Vec<u8>> = pem_blocks(&cert_text, "CERTIFICATE").into_iter().map(|b| b.1).collect();
    let certs: Vec<(Certificate, &Vec<u8>)> = ders
        .iter()
        .map(|d| Certificate::from_der(d).map(|c| (c, d)))
        .collect::<Result<_, _>>()
        .map_err(|_| "bad_certificate")?;
    if certs.is_empty() {
        return Err("bad_certificate");
    }
    let key_text = fs::read_to_string(key).map_err(|_| "key_format")?;
    let key = read_key(&key_text, password)?;
    let public = key.to_public_key().to_public_key_der().map_err(|_| "key_format")?;
    let (leaf, leaf_der) = certs
        .iter()
        .find(|(c, _)| {
            // Apple's certificate is issued by Apple, never self-signed.
            c.tbs_certificate.subject != c.tbs_certificate.issuer && c.tbs_certificate
                .subject_public_key_info
                .to_der()
                .is_ok_and(|spki| spki == public.as_bytes())
        })
        .ok_or("key_mismatch")?;
    let not_after = leaf.tbs_certificate.validity.not_after.to_unix_duration().as_secs();
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_or(0, |d| d.as_secs());
    if not_after < now {
        return Err("expired");
    }
    let issuer = certs.iter().find(|(c, _)| {
        c.tbs_certificate.subject == leaf.tbs_certificate.issuer
            && c.tbs_certificate.subject != c.tbs_certificate.issuer
    });
    let record = fs::read(record).map_err(|_| "bad_record")?;
    let (emails, phones) = record_hashes(&record);
    if emails.is_empty() && phones.is_empty() {
        return Err("bad_record");
    }
    let pk8 = key.to_pkcs8_der().map_err(|_| "key_format")?;

    let write = || -> io::Result<()> {
        use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
        let _ = fs::remove_dir_all(out);
        fs::DirBuilder::new().recursive(true).mode(0o700).create(out)?;
        let mut files: Vec<(&str, &[u8])> =
            vec![(CERT, leaf_der), (KEY, pk8.as_bytes()), (RECORD, &record)];
        if let Some((_, der)) = issuer {
            files.push((INTERMEDIATE, der));
        }
        for (name, data) in files {
            fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .mode(0o600)
                .open(out.join(name))?
                .write_all(data)?;
        }
        Ok(())
    };
    write().map_err(|_| "write_failed")?;
    Ok(Imported { not_after_unix: not_after })
}

pub fn load(dir: &Path) -> Res<(Identity, Vec<u8>)> {
    let read = |n: &str| fs::read(dir.join(n)).map_err(|_| "no_identity");
    let chain = fs::read(dir.join(INTERMEDIATE)).ok().into_iter().collect();
    Ok((Identity::from_der(read(CERT)?, chain, read(KEY)?), read(RECORD)?))
}

/// SHA-256 values in the `<array>` that follows `<key>name</key>`, as hex.
/// What follows `<key>{name}</key>`, from its value's opening tag on; None if the key is absent.
fn value_after<'a>(blob: &'a str, name: &str) -> Option<&'a str> {
    let key = format!("<key>{name}</key>");
    let at = blob.find(&key)? + key.len();
    Some(blob[at..].trim_start())
}

fn hash_array(blob: &str, name: &str) -> Vec<String> {
    // The value must be the very next element: an empty `<array/>` must not borrow the next key's array.
    let Some(rest) = value_after(blob, name) else { return Vec::new() };
    let Some(body) = rest.strip_prefix("<array>") else { return Vec::new() };
    let Some(end) = body.find("</array>") else { return Vec::new() };
    let mut out = Vec::new();
    for item in body[..end].split("</").filter_map(|s| s.rsplit_once('>')) {
        let text: String = item.1.chars().filter(|c| !c.is_whitespace()).collect();
        if text.len() == 64 && text.bytes().all(|b| b.is_ascii_hexdigit()) {
            out.push(text.to_ascii_lowercase());
        } else if let Ok(raw) = base64::engine::general_purpose::STANDARD.decode(&text) {
            if raw.len() == 32 {
                out.push(raw.iter().map(|b| format!("{b:02x}")).collect());
            }
        }
    }
    out
}

pub fn record_hashes(record: &[u8]) -> (Vec<String>, Vec<String>) {
    // Latin-1: the plist is embedded in binary CMS.
    let text: String = record.iter().map(|&b| b as char).collect();
    (hash_array(&text, "ValidatedEmailHashes"), hash_array(&text, "ValidatedPhoneHashes"))
}

/// The four 2-byte prefixes of the Bluetooth advert: Apple ID, phone, email,
/// second email.
pub fn ble_hashes(record: &[u8]) -> String {
    let (emails, phones) = record_hashes(record);
    let first = |v: &[String], i: usize| v.get(i).map_or("0000", |h| &h[..4]).to_string();
    [first(&emails, 0), first(&phones, 0), first(&emails, 0), first(&emails, 1)].concat()
}

/// The account identifier in a record, the same on all of one Apple ID's devices.
pub fn alt_dsid(record: &[u8]) -> Option<String> {
    let text: String = record.iter().map(|&b| b as char).collect();
    let body = value_after(&text, "altDsID")?.strip_prefix("<string>")?;
    let value = body.get(..body.find("</string>")?)?.trim();
    (!value.is_empty()).then(|| value.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_array_does_not_take_the_next_one() {
        let h = "ab".repeat(32);
        let blob = format!(
            "<key>ValidatedEmailHashes</key><array/><key>ValidatedPhoneHashes</key><array><string>{h}</string></array>"
        );
        assert!(hash_array(&blob, "ValidatedEmailHashes").is_empty());
        assert_eq!(hash_array(&blob, "ValidatedPhoneHashes"), vec![h]);
    }

    #[test]
    fn alt_dsid_needs_its_own_string() {
        assert_eq!(alt_dsid(b"<key>altDsID</key>\n  <string> 001 </string>"), Some("001".into()));
        assert_eq!(alt_dsid(b"<key>altDsID</key><string/><key>x</key><string>other</string>"), None);
    }
}
