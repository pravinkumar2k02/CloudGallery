//! The date a photo was taken, from the EXIF block of a JPEG.
//!
//! Only this one fact is read, by walking the few structures that lead to it; anything odd gives
//! `None` and the caller falls back on the file's own dates.

/// A date and time as the camera wrote it, with no time zone.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WallClock {
    pub year: i32,
    pub month: u32,
    pub day: u32,
    pub hour: u32,
    pub minute: u32,
    pub second: u32,
}

/// What a photo says about when it was taken.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct TakenAt {
    /// The camera's clock.
    pub clock: WallClock,
    /// Minutes east of UTC, when the camera recorded its time zone.
    pub offset_minutes: Option<i32>,
}

/// The TIFF block inside the first EXIF segment of a JPEG.
fn tiff_of_jpeg(jpeg: &[u8]) -> Option<&[u8]> {
    if !jpeg.starts_with(&[0xFF, 0xD8]) {
        return None;
    }
    let mut at = 2;
    while at + 4 <= jpeg.len() {
        if jpeg[at] != 0xFF {
            return None;
        }
        let marker = jpeg[at + 1];
        if marker == 0xFF {
            at += 1;
            continue;
        }
        // Start of scan or end of image: the metadata segments are behind us.
        if marker == 0xDA || marker == 0xD9 {
            return None;
        }
        let length = usize::from(u16::from_be_bytes([jpeg[at + 2], jpeg[at + 3]]));
        let body = jpeg.get(at + 4..at + 2 + length)?;
        if marker == 0xE1 && body.starts_with(b"Exif\0\0") {
            return Some(&body[6..]);
        }
        at += 2 + length;
    }
    None
}

struct Tiff<'a> {
    data: &'a [u8],
    little: bool,
}

impl Tiff<'_> {
    fn u16(&self, at: usize) -> Option<u16> {
        let b: [u8; 2] = self.data.get(at..at + 2)?.try_into().ok()?;
        Some(if self.little { u16::from_le_bytes(b) } else { u16::from_be_bytes(b) })
    }

    fn u32(&self, at: usize) -> Option<u32> {
        let b: [u8; 4] = self.data.get(at..at + 4)?.try_into().ok()?;
        Some(if self.little { u32::from_le_bytes(b) } else { u32::from_be_bytes(b) })
    }

    /// The entries of the directory at `offset`: (tag, type, count, where the value field is).
    fn entries(&self, offset: usize) -> Option<Vec<(u16, u16, u32, usize)>> {
        let count = usize::from(self.u16(offset)?);
        (0..count)
            .map(|i| {
                let at = offset + 2 + i * 12;
                Some((self.u16(at)?, self.u16(at + 2)?, self.u32(at + 4)?, at + 8))
            })
            .collect()
    }

    /// An ASCII value, which lives in the entry itself when it is four bytes or fewer.
    fn text(&self, entry: (u16, u16, u32, usize)) -> Option<&str> {
        let (_, kind, count, field) = entry;
        if kind != 2 || !(1..=64).contains(&count) {
            return None;
        }
        let count = count as usize;
        let start = if count <= 4 { field } else { self.u32(field)? as usize };
        let raw = self.data.get(start..start + count)?;
        std::str::from_utf8(raw.split(|b| *b == 0).next()?).ok()
    }
}

fn parse_clock(text: &str) -> Option<WallClock> {
    // "2025:03:01 10:00:00"
    let bytes = text.as_bytes();
    if bytes.len() < 19 || bytes[4] != b':' || bytes[7] != b':' || bytes[10] != b' ' || bytes[13] != b':' || bytes[16] != b':' {
        return None;
    }
    let number = |from: usize, to: usize| text.get(from..to)?.parse::<u32>().ok();
    let clock = WallClock {
        year: i32::try_from(number(0, 4)?).ok()?,
        month: number(5, 7)?,
        day: number(8, 10)?,
        hour: number(11, 13)?,
        minute: number(14, 16)?,
        second: number(17, 19)?,
    };
    // Cameras write zeros for "unknown"; that is no date.
    let plausible = (1..=12).contains(&clock.month) && (1..=31).contains(&clock.day) && clock.hour < 24 && clock.minute < 60 && clock.second < 61 && clock.year >= 1970;
    plausible.then_some(clock)
}

fn parse_offset(text: &str) -> Option<i32> {
    // "+05:30"
    let bytes = text.as_bytes();
    if bytes.len() < 6 || !matches!(bytes[0], b'+' | b'-') || bytes[3] != b':' {
        return None;
    }
    let hours: i32 = text.get(1..3)?.parse().ok()?;
    let minutes: i32 = text.get(4..6)?.parse().ok()?;
    if hours > 14 || minutes > 59 {
        return None;
    }
    let total = hours * 60 + minutes;
    Some(if bytes[0] == b'-' { -total } else { total })
}

/// When the JPEG says it was taken: the original capture time if there is one, else the time the
/// file was digitised or last edited.
pub fn taken_at(jpeg: &[u8]) -> Option<TakenAt> {
    let data = tiff_of_jpeg(jpeg)?;
    let little = match data.get(..4)? {
        b"II*\0" => true,
        b"MM\0*" => false,
        _ => return None,
    };
    let tiff = Tiff { data, little };
    let first = tiff.entries(tiff.u32(4)? as usize)?;
    let exif = first.iter().find(|e| e.0 == 0x8769).and_then(|e| tiff.entries(tiff.u32(e.3)? as usize));
    let find = |entries: &[(u16, u16, u32, usize)], tag: u16| entries.iter().copied().find(|e| e.0 == tag);
    let clock = exif
        .as_deref()
        .and_then(|e| find(e, 0x9003).or_else(|| find(e, 0x9004)))
        .or_else(|| find(&first, 0x0132))
        .and_then(|entry| tiff.text(entry))
        .and_then(parse_clock)?;
    let offset_minutes = exif.as_deref().and_then(|e| find(e, 0x9011)).and_then(|entry| tiff.text(entry)).and_then(parse_offset);
    Some(TakenAt { clock, offset_minutes })
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A JPEG with an EXIF block holding the given tags, in the given byte order.
    pub(crate) fn jpeg_with(little: bool, original: Option<&str>, offset: Option<&str>, modified: Option<&str>) -> Vec<u8> {
        let put16 = |v: u16| if little { v.to_le_bytes() } else { v.to_be_bytes() };
        let put32 = |v: u32| if little { v.to_le_bytes() } else { v.to_be_bytes() };
        let ascii = |t: &str| [t.as_bytes(), &[0]].concat();
        // Layout: header (8) | IFD0 | EXIF IFD | strings
        let ifd0_entries = u16::from(modified.is_some()) + 1;
        let exif_entries = u16::from(original.is_some()) + u16::from(offset.is_some());
        let ifd0_at = 8usize;
        let exif_at = ifd0_at + 2 + usize::from(ifd0_entries) * 12 + 4;
        let strings_at = exif_at + 2 + usize::from(exif_entries) * 12 + 4;
        let mut strings: Vec<u8> = Vec::new();
        let mut place = |text: &str| {
            let at = strings_at + strings.len();
            strings.extend(ascii(text));
            (text.len() as u32 + 1, at as u32)
        };
        let mut ifd0 = Vec::new();
        if let Some(text) = modified {
            let (count, at) = place(text);
            ifd0.extend([&put16(0x0132)[..], &put16(2), &put32(count), &put32(at)].concat());
        }
        ifd0.extend([&put16(0x8769)[..], &put16(4), &put32(1), &put32(exif_at as u32)].concat());
        let mut exif = Vec::new();
        if let Some(text) = original {
            let (count, at) = place(text);
            exif.extend([&put16(0x9003)[..], &put16(2), &put32(count), &put32(at)].concat());
        }
        if let Some(text) = offset {
            let (count, at) = place(text);
            exif.extend([&put16(0x9011)[..], &put16(2), &put32(count), &put32(at)].concat());
        }
        let mut tiff = if little { b"II*\0".to_vec() } else { b"MM\0*".to_vec() };
        tiff.extend(put32(8));
        tiff.extend(put16(ifd0_entries));
        tiff.extend(&ifd0);
        tiff.extend(put32(0));
        tiff.extend(put16(exif_entries));
        tiff.extend(&exif);
        tiff.extend(put32(0));
        tiff.extend(&strings);
        let segment = [b"Exif\0\0".as_slice(), &tiff].concat();
        let mut jpeg = vec![0xFF, 0xD8, 0xFF, 0xE1];
        jpeg.extend(((segment.len() + 2) as u16).to_be_bytes());
        jpeg.extend(segment);
        jpeg.extend([0xFF, 0xDA, 0, 2]);
        jpeg
    }

    fn clock(y: i32, mo: u32, d: u32, h: u32, mi: u32, s: u32) -> WallClock {
        WallClock { year: y, month: mo, day: d, hour: h, minute: mi, second: s }
    }

    #[test]
    fn the_capture_time_is_read_in_either_byte_order() {
        for little in [true, false] {
            let jpeg = jpeg_with(little, Some("2025:03:01 10:20:30"), None, Some("2026:01:01 00:00:00"));
            let taken = taken_at(&jpeg).unwrap();
            assert_eq!(taken.clock, clock(2025, 3, 1, 10, 20, 30), "little-endian: {little}");
            assert_eq!(taken.offset_minutes, None);
        }
    }

    #[test]
    fn the_time_zone_is_read_when_the_camera_wrote_one() {
        let jpeg = jpeg_with(true, Some("2025:03:01 10:20:30"), Some("+05:30"), None);
        assert_eq!(taken_at(&jpeg).unwrap().offset_minutes, Some(330));
        let jpeg = jpeg_with(false, Some("2025:03:01 10:20:30"), Some("-08:00"), None);
        assert_eq!(taken_at(&jpeg).unwrap().offset_minutes, Some(-480));
    }

    #[test]
    fn the_edit_time_is_the_fallback_and_nonsense_is_no_date() {
        let jpeg = jpeg_with(true, None, None, Some("2024:12:25 08:00:00"));
        assert_eq!(taken_at(&jpeg).unwrap().clock, clock(2024, 12, 25, 8, 0, 0));
        assert!(taken_at(&jpeg_with(true, Some("0000:00:00 00:00:00"), None, None)).is_none(), "a camera's 'unknown'");
        assert!(taken_at(&jpeg_with(true, Some("not a date at all!!"), None, None)).is_none());
    }

    #[test]
    fn anything_else_is_quietly_no_date() {
        assert!(taken_at(b"").is_none());
        assert!(taken_at(b"GIF89a....").is_none());
        assert!(taken_at(&[0xFF, 0xD8, 0xFF, 0xE0, 0, 2]).is_none(), "no EXIF segment");
        let mut cut = jpeg_with(true, Some("2025:03:01 10:20:30"), None, None);
        for length in 0..cut.len() {
            let _ = taken_at(&cut[..length]);
        }
        cut[12] = 0xFF;
        let _ = taken_at(&cut);
    }
}
