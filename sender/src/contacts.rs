//! Hashes the emails and phone numbers of a vCard export the way Apple's
//! validation records do: SHA-256 of the lowercased address, or of the number
//! in digits with its country code.

use std::collections::BTreeSet;

use sha2::{Digest, Sha256};

fn hex(s: &str) -> String {
    Sha256::digest(s.as_bytes()).iter().map(|b| format!("{b:02x}")).collect()
}

/// Every way `number` may be spelled with a country code. A number written
/// without one is tried with each of `codes`.
fn phones(number: &str, codes: &[&str]) -> Vec<String> {
    let international = number.trim_start().starts_with('+');
    let digits: String = number.chars().filter(char::is_ascii_digit).collect();
    if digits.len() < 6 {
        return Vec::new();
    }
    if international {
        return vec![digits];
    }
    if let Some(rest) = digits.strip_prefix("00") {
        return vec![rest.to_string()];
    }
    let national = digits.strip_prefix('0').unwrap_or(&digits);
    let mut out: Vec<String> = codes.iter().map(|c| format!("{c}{national}")).collect();
    out.push(digits);
    out
}

/// The contacts in `vcard` and the hashes for them.
pub fn hashes(vcard: &str, codes: &[&str]) -> (usize, BTreeSet<String>) {
    // Unfold: a line starting with a space or tab continues the previous one.
    let text = vcard.replace("\r\n", "\n").replace("\n ", "").replace("\n\t", "");
    let mut cards = 0;
    let mut out = BTreeSet::new();
    for line in text.lines() {
        let Some((name, value)) = line.split_once(':') else { continue };
        let property = name.split(';').next().unwrap_or_default();
        let property = property.rsplit('.').next().unwrap_or_default().to_ascii_uppercase();
        match property.as_str() {
            "BEGIN" if value.trim().eq_ignore_ascii_case("VCARD") => cards += 1,
            "EMAIL" if !value.trim().is_empty() => {
                out.insert(hex(value.trim()));
                out.insert(hex(&value.trim().to_lowercase()));
            }
            "TEL" => out.extend(phones(value.trim_start_matches("tel:"), codes).iter().map(|p| hex(p))),
            _ => {}
        }
    }
    (cards, out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spellings_match_apples() {
        let card = "BEGIN:VCARD\r\nitem1.EMAIL;type=HOME:Foo@Example.COM\r\nTEL;type=CELL:0412 345 678\r\nTEL:+852 9123-4567\r\nTEL:6123\r\n 4567\r\nEND:VCARD\r\n";
        let (cards, got) = hashes(card, &["61", "852"]);
        assert_eq!(cards, 1);
        for expected in ["Foo@Example.COM", "foo@example.com", "61412345678", "85291234567", "85261234567"] {
            assert!(got.contains(&hex(expected)), "{expected}");
        }
    }
}
