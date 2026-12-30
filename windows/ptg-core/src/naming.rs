//! What Telegram can read about an upload: random identifiers and counters only.

/// Caption of every media part.
pub const MEDIA_CAPTION: &str = "PTG1 M";
/// Caption of every catalog.
pub const CATALOG_CAPTION: &str = "PTG1 C";

/// A recognised remote file name.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Parsed {
    /// `ptg_<objectId>_<partIndex>_<attempt>.ptg`
    MediaPart {
        /// 32 lower-case hex digits.
        object_id: String,
        /// Zero-based part number.
        part_index: u32,
    },
    /// `ptgc_<vaultId>_<sequence>_<attempt>.ptg`
    Catalog {
        /// 32 lower-case hex digits.
        vault_id: String,
        /// Strictly increasing per vault.
        sequence: i64,
    },
}

fn is_lower_hex(text: &str, len: usize) -> bool {
    text.len() == len && text.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
}

fn is_digits(text: &str, max_len: usize) -> bool {
    (1..=max_len).contains(&text.len()) && text.bytes().all(|b| b.is_ascii_digit())
}

/// `ptg_<objectId>_<partIndex>_<attempt>.ptg`, the name of one uploaded part. `attempt` is 16
/// random hex digits, so a name identifies one exact ciphertext.
pub fn media_file_name(object_id: &str, part_index: u32, attempt: &str) -> String {
    debug_assert!(is_lower_hex(object_id, 32) && is_lower_hex(attempt, 16));
    format!("ptg_{object_id}_{part_index}_{attempt}.ptg")
}

/// Recognises a file name written by the Android app.
pub fn parse(file_name: &str) -> Option<Parsed> {
    let stem = file_name.strip_suffix(".ptg")?;
    if let Some(rest) = stem.strip_prefix("ptgc_") {
        let mut it = rest.split('_');
        let (vault, sequence, attempt) = (it.next()?, it.next()?, it.next()?);
        if it.next().is_some() || !is_lower_hex(vault, 32) || !is_digits(sequence, 18) || !is_lower_hex(attempt, 16) {
            return None;
        }
        return Some(Parsed::Catalog { vault_id: vault.to_owned(), sequence: sequence.parse().ok()? });
    }
    let rest = stem.strip_prefix("ptg_")?;
    let mut it = rest.split('_');
    let (object, index, attempt) = (it.next()?, it.next()?, it.next()?);
    if it.next().is_some() || !is_lower_hex(object, 32) || !is_digits(index, 6) || !is_lower_hex(attempt, 16) {
        return None;
    }
    Some(Parsed::MediaPart { object_id: object.to_owned(), part_index: index.parse().ok()? })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognises_both_kinds_and_rejects_the_rest() {
        let object = "a".repeat(32);
        let attempt = "0123456789abcdef";
        assert_eq!(
            parse(&format!("ptg_{object}_3_{attempt}.ptg")),
            Some(Parsed::MediaPart { object_id: object.clone(), part_index: 3 })
        );
        assert_eq!(
            parse(&format!("ptgc_{object}_77_{attempt}.ptg")),
            Some(Parsed::Catalog { vault_id: object.clone(), sequence: 77 })
        );
        assert_eq!(parse(&format!("ptg_{object}_3_{attempt}.jpg")), None);
        assert_eq!(parse(&format!("ptg_{}_3_{attempt}.ptg", "A".repeat(32))), None);
        assert_eq!(parse(&format!("ptg_{object}_1234567_{attempt}.ptg")), None);
        assert_eq!(parse("holiday.jpg"), None);
    }
}
