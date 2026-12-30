//! The 160-bit recovery key in Crockford base32 with a 20-bit checksum, as the app shows it.

use crate::crypto::sha256;

/// Key length in bytes.
pub const KEY_BYTES: usize = 20;
const ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";
const DATA_CHARS: usize = 32;
const CHECK_CHARS: usize = 4;

/// Upper-cases, drops everything but letters and digits, and maps the look-alikes O, I and L.
pub fn normalize(input: &str) -> String {
    input
        .to_uppercase()
        .chars()
        .filter(|c| c.is_alphanumeric())
        .map(|c| match c {
            'O' => '0',
            'I' | 'L' => '1',
            other => other,
        })
        .collect()
}

/// Returns the key, or `None` when the text is not a well-formed key with a matching checksum.
pub fn parse(input: &str) -> Option<[u8; KEY_BYTES]> {
    let text: Vec<char> = normalize(input).chars().collect();
    if text.len() != DATA_CHARS + CHECK_CHARS {
        return None;
    }
    let values: Option<Vec<u32>> = text
        .iter()
        .map(|c| ALPHABET.iter().position(|a| *a as char == *c).map(|p| p as u32))
        .collect();
    let values = values?;
    let mut key = [0u8; KEY_BYTES];
    let (mut buffer, mut bits, mut index) = (0u32, 0u32, 0usize);
    for value in &values[..DATA_CHARS] {
        buffer = (buffer << 5) | value;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            key[index] = (buffer >> bits) as u8;
            index += 1;
            buffer &= (1 << bits) - 1;
        }
    }
    let wanted: String = text[DATA_CHARS..].iter().collect();
    (checksum(&key) == wanted).then_some(key)
}

/// Formats a key as nine groups of four characters.
pub fn format(key: &[u8; KEY_BYTES]) -> String {
    let all = encode(key, DATA_CHARS) + &checksum(key);
    all.as_bytes().chunks(4).map(|c| std::str::from_utf8(c).unwrap()).collect::<Vec<_>>().join("-")
}

fn checksum(key: &[u8; KEY_BYTES]) -> String {
    encode(&sha256(&[b"ptg-recovery-key-v1", key]), CHECK_CHARS)
}

fn encode(bytes: &[u8], chars: usize) -> String {
    let mut out = String::with_capacity(chars);
    let (mut buffer, mut bits, mut index) = (0u32, 0u32, 0usize);
    while out.len() < chars {
        if bits < 5 {
            buffer = (buffer << 8) | u32::from(bytes[index]);
            index += 1;
            bits += 8;
        }
        bits -= 5;
        out.push(ALPHABET[((buffer >> bits) & 31) as usize] as char);
        buffer &= (1 << bits) - 1;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trips_and_tolerates_formatting() {
        let key: [u8; 20] = std::array::from_fn(|i| (i * 13 + 5) as u8);
        let text = format(&key);
        assert_eq!(text.len(), 36 + 8);
        assert_eq!(parse(&text), Some(key));
        assert_eq!(parse(&text.to_lowercase().replace('-', " ")), Some(key));
        // The look-alike letters are accepted: O reads as 0, I and L as 1.
        let confusable = text.replace('0', "O").replace('1', "l");
        assert_eq!(parse(&confusable), Some(key));
    }

    #[test]
    fn checksum_catches_single_character_typos() {
        let key: [u8; 20] = std::array::from_fn(|i| (i * 7 + 1) as u8);
        let text = format(&key);
        let mut chars: Vec<char> = text.chars().collect();
        let position = chars.iter().position(|c| *c != '-').unwrap();
        chars[position] = if chars[position] == 'A' { 'B' } else { 'A' };
        assert_eq!(parse(&chars.into_iter().collect::<String>()), None);
        assert_eq!(parse("not a key"), None);
    }
}
