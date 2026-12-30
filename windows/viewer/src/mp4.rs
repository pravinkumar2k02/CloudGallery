//! Reads the display rotation of an MP4/MOV file without decoding it.
//!
//! Phones store portrait videos as sideways pictures plus a transformation matrix in the track
//! header. The Windows media engine does not turn that into a correct picture on its own (its
//! output was measured to come out wrong for every non-zero rotation), so the player hides the
//! matrix from the engine, which then delivers the plain stored picture, and rotates frames itself.

use crate::video::RandomRead;

/// Identity matrix in the file's 16.16 / 2.30 fixed-point layout.
const IDENTITY: [i32; 9] = [0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x4000_0000];
const MATRIX_BYTES: usize = 36;

/// What the player needs to know about a file's orientation.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Orientation {
    /// Clockwise degrees the picture must be turned to appear upright: 0, 90, 180 or 270.
    pub rotation: u32,
    /// Offsets of transformation matrices to replace with the identity.
    pub matrices: Vec<u64>,
}

/// The bytes that replace a matrix.
pub fn identity_bytes() -> [u8; MATRIX_BYTES] {
    let mut out = [0u8; MATRIX_BYTES];
    for (index, value) in IDENTITY.iter().enumerate() {
        out[index * 4..index * 4 + 4].copy_from_slice(&value.to_be_bytes());
    }
    out
}

fn read_exact(source: &dyn RandomRead, offset: u64, buf: &mut [u8]) -> Option<()> {
    let mut done = 0;
    while done < buf.len() {
        match source.read_some(offset + done as u64, &mut buf[done..]) {
            Ok(0) | Err(_) => return None,
            Ok(n) => done += n,
        }
    }
    Some(())
}

/// One box: its kind, where its contents start and where it ends.
struct BoxInfo {
    kind: [u8; 4],
    start: u64,
    end: u64,
}

fn read_box(source: &dyn RandomRead, at: u64, limit: u64) -> Option<BoxInfo> {
    if at.checked_add(8)? > limit {
        return None;
    }
    let mut head = [0u8; 8];
    read_exact(source, at, &mut head)?;
    let size = u64::from(u32::from_be_bytes(head[..4].try_into().ok()?));
    let kind: [u8; 4] = head[4..].try_into().ok()?;
    let (header, size) = match size {
        0 => (8, limit - at),
        1 => {
            let mut big = [0u8; 8];
            read_exact(source, at + 8, &mut big)?;
            (16, u64::from_be_bytes(big))
        }
        n => (8, n),
    };
    if size < header || at.checked_add(size)? > limit {
        return None;
    }
    Some(BoxInfo { kind, start: at + header, end: at + size })
}

fn children(source: &dyn RandomRead, start: u64, end: u64) -> impl Iterator<Item = BoxInfo> + '_ {
    let mut at = start;
    std::iter::from_fn(move || {
        let found = read_box(source, at, end)?;
        at = found.end;
        Some(found)
    })
}

/// Matrix classification: `(a, b, c, d)` in 16.16 form.
fn rotation_of(matrix: &[i32; 9]) -> Option<u32> {
    const ONE: i32 = 0x10000;
    match (matrix[0], matrix[1], matrix[3], matrix[4]) {
        (ONE, 0, 0, ONE) => Some(0),
        (0, ONE, c, 0) if c == -ONE => Some(90),
        (a, 0, 0, d) if a == -ONE && d == -ONE => Some(180),
        (0, b, ONE, 0) if b == -ONE => Some(270),
        _ => None,
    }
}

fn parse_matrix(raw: &[u8; MATRIX_BYTES]) -> [i32; 9] {
    let mut out = [0i32; 9];
    for (index, slot) in out.iter_mut().enumerate() {
        *slot = i32::from_be_bytes([raw[index * 4], raw[index * 4 + 1], raw[index * 4 + 2], raw[index * 4 + 3]]);
    }
    out
}

fn read_matrix(source: &dyn RandomRead, at: u64) -> Option<[i32; 9]> {
    let mut raw = [0u8; MATRIX_BYTES];
    read_exact(source, at, &mut raw)?;
    Some(parse_matrix(&raw))
}

/// Finds the rotation of the first video track and every matrix that carries one.
///
/// Anything unexpected yields the default (no rotation, nothing to hide), which leaves the file
/// exactly as it is.
pub fn inspect(source: &dyn RandomRead) -> Orientation {
    let mut result = Orientation::default();
    let length = source.len();
    let Some(moov) = children(source, 0, length).find(|b| &b.kind == b"moov") else { return result };
    let mut video_found = false;
    for item in children(source, moov.start, moov.end) {
        match &item.kind {
            b"mvhd" => {
                let mut version = [0u8; 1];
                if read_exact(source, item.start, &mut version).is_none() {
                    continue;
                }
                let at = item.start + if version[0] == 1 { 48 } else { 36 };
                if read_matrix(source, at).is_some_and(|m| rotation_of(&m).is_some_and(|r| r != 0)) {
                    result.matrices.push(at);
                }
            }
            b"trak" => {
                let Some(tkhd) = children(source, item.start, item.end).find(|b| &b.kind == b"tkhd") else { continue };
                let mut version = [0u8; 1];
                if read_exact(source, tkhd.start, &mut version).is_none() {
                    continue;
                }
                let at = tkhd.start + if version[0] == 1 { 52 } else { 40 };
                let Some(matrix) = read_matrix(source, at) else { continue };
                let mut size = [0u8; 8];
                let is_video = read_exact(source, at + MATRIX_BYTES as u64, &mut size).is_some()
                    && u32::from_be_bytes(size[..4].try_into().unwrap_or([0; 4])) != 0
                    && u32::from_be_bytes(size[4..].try_into().unwrap_or([0; 4])) != 0;
                match rotation_of(&matrix) {
                    Some(0) | None => {}
                    Some(degrees) => {
                        result.matrices.push(at);
                        if is_video && !video_found {
                            result.rotation = degrees;
                        }
                    }
                }
                video_found |= is_video;
            }
            _ => {}
        }
    }
    result
}

/// Turns a frame clockwise by `degrees` (0, 90, 180, 270); returns the pixels and the new size.
pub fn rotate<T: Copy>(pixels: Vec<T>, width: usize, height: usize, degrees: u32) -> (Vec<T>, usize, usize) {
    debug_assert_eq!(pixels.len(), width * height);
    match degrees {
        90 => {
            let mut out = Vec::with_capacity(pixels.len());
            // The new row `y` is the old column `y` read bottom to top.
            for y in 0..width {
                for x in 0..height {
                    out.push(pixels[(height - 1 - x) * width + y]);
                }
            }
            (out, height, width)
        }
        180 => {
            let mut out = pixels;
            out.reverse();
            (out, width, height)
        }
        270 => {
            let mut out = Vec::with_capacity(pixels.len());
            // The new row `y` is the old column `width - 1 - y` read top to bottom.
            for y in 0..width {
                for x in 0..height {
                    out.push(pixels[x * width + (width - 1 - y)]);
                }
            }
            (out, height, width)
        }
        _ => (pixels, width, height),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Bytes(Vec<u8>);

    impl RandomRead for Bytes {
        fn len(&self) -> u64 {
            self.0.len() as u64
        }
        fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
            let start = (offset as usize).min(self.0.len());
            let n = buf.len().min(self.0.len() - start);
            buf[..n].copy_from_slice(&self.0[start..start + n]);
            Ok(n)
        }
    }

    fn make_box(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = ((payload.len() + 8) as u32).to_be_bytes().to_vec();
        out.extend_from_slice(kind);
        out.extend_from_slice(payload);
        out
    }

    fn tkhd(version: u8, matrix: [i32; 9], width: u32, height: u32) -> Vec<u8> {
        let mut payload = vec![version, 0, 0, 0];
        payload.extend(vec![0u8; if version == 1 { 32 } else { 20 }]); // times, id, duration
        payload.extend([0u8; 16]); // reserved, layer, group, volume
        for value in matrix {
            payload.extend(value.to_be_bytes());
        }
        payload.extend((width << 16).to_be_bytes());
        payload.extend((height << 16).to_be_bytes());
        make_box(b"tkhd", &payload)
    }

    fn file(tracks: Vec<Vec<u8>>) -> Vec<u8> {
        let mut moov = make_box(b"mvhd", &[0u8; 100]);
        for track in tracks {
            moov.extend(make_box(b"trak", &track));
        }
        let mut out = make_box(b"ftyp", b"isom\0\0\0\0isom");
        out.extend(make_box(b"mdat", &[7u8; 1000]));
        out.extend(make_box(b"moov", &moov));
        out
    }

    const ONE: i32 = 0x10000;

    #[test]
    fn finds_each_rotation_after_the_media_data() {
        let cases = [
            ([ONE, 0, 0, 0, ONE, 0, 0, 0, 0x4000_0000], 0, 0),
            ([0, ONE, 0, -ONE, 0, 0, 0, 0, 0x4000_0000], 90, 1),
            ([-ONE, 0, 0, 0, -ONE, 0, 0, 0, 0x4000_0000], 180, 1),
            ([0, -ONE, 0, ONE, 0, 0, 0, 0, 0x4000_0000], 270, 1),
        ];
        for (matrix, degrees, hidden) in cases {
            for version in [0u8, 1] {
                let bytes = file(vec![tkhd(version, matrix, 640, 360)]);
                let found = inspect(&Bytes(bytes.clone()));
                assert_eq!(found.rotation, degrees, "version {version}");
                assert_eq!(found.matrices.len(), hidden);
                for at in &found.matrices {
                    let read = read_matrix(&Bytes(bytes.clone()), *at).unwrap();
                    assert_eq!(rotation_of(&read), Some(degrees));
                }
            }
        }
    }

    #[test]
    fn audio_tracks_do_not_set_the_rotation() {
        let sideways = [0, ONE, 0, -ONE, 0, 0, 0, 0, 0x4000_0000];
        let upright = [ONE, 0, 0, 0, ONE, 0, 0, 0, 0x4000_0000];
        let found = inspect(&Bytes(file(vec![tkhd(0, upright, 0, 0), tkhd(0, sideways, 1080, 1920)])));
        assert_eq!(found.rotation, 90);
    }

    #[test]
    fn damaged_or_foreign_files_are_left_alone() {
        assert_eq!(inspect(&Bytes(Vec::new())), Orientation::default());
        assert_eq!(inspect(&Bytes(vec![0xFF; 64])), Orientation::default());
        let mut truncated = file(vec![tkhd(0, [0, ONE, 0, -ONE, 0, 0, 0, 0, 0x4000_0000], 640, 360)]);
        truncated.truncate(truncated.len() - 30);
        assert_eq!(inspect(&Bytes(truncated)), Orientation::default());
    }

    #[test]
    fn rotating_pixels_matches_a_clockwise_quarter_turn() {
        // 3 wide, 2 high:  1 2 3 / 4 5 6
        let source = vec![1, 2, 3, 4, 5, 6];
        assert_eq!(rotate(source.clone(), 3, 2, 90), (vec![4, 1, 5, 2, 6, 3], 2, 3));
        assert_eq!(rotate(source.clone(), 3, 2, 180), (vec![6, 5, 4, 3, 2, 1], 3, 2));
        assert_eq!(rotate(source.clone(), 3, 2, 270), (vec![3, 6, 2, 5, 1, 4], 2, 3));
        assert_eq!(rotate(source.clone(), 3, 2, 0), (source, 3, 2));
    }

    #[test]
    fn identity_matrix_is_recognised_as_no_rotation() {
        assert_eq!(rotation_of(&parse_matrix(&identity_bytes())), Some(0));
    }
}
