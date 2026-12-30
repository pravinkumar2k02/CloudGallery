//! Small formatting helpers.

use std::{
    fs::{File, OpenOptions},
    io::ErrorKind,
    path::{Path, PathBuf},
};
use windows::{
    Win32::{
        Foundation::{FILETIME, SYSTEMTIME},
        System::Time::{FileTimeToSystemTime, SystemTimeToTzSpecificLocalTime},
        UI::{Shell::ShellExecuteW, WindowsAndMessaging::SW_SHOWNORMAL},
    },
    core::{HSTRING, w},
};

/// Whether `url` is an ordinary secure web address that is fine to hand to the browser.
pub fn is_web_address(url: &str) -> bool {
    url.len() > "https://".len()
        && url.len() <= 2048
        && url.starts_with("https://")
        && url.bytes().all(|b| b.is_ascii_graphic())
}

/// Opens a secure web page in the user's default browser. Returns whether Windows accepted it.
///
/// egui's own `open_url` does nothing here, because the build leaves out its browser support
/// (it pulls in another crate), so links go through the Windows shell instead.
pub fn open_web_page(url: &str) -> bool {
    if !is_web_address(url) {
        return false;
    }
    // SAFETY: both strings are valid, NUL-terminated wide strings that outlive the call, and no
    // window handle or working directory is passed.
    let result = unsafe { ShellExecuteW(None, w!("open"), &HSTRING::from(url), None, None, SW_SHOWNORMAL) };
    // ShellExecuteW reports success with a value above 32.
    result.0 as isize > 32
}

/// Shows a folder in Windows Explorer. Returns whether Windows accepted it.
pub fn open_folder(folder: &Path) -> bool {
    if !folder.is_dir() {
        return false;
    }
    // SAFETY: as in `open_web_page`; the path is a valid wide string that outlives the call.
    let result = unsafe { ShellExecuteW(None, w!("open"), &HSTRING::from(folder.as_os_str()), None, None, SW_SHOWNORMAL) };
    result.0 as isize > 32
}

/// A calendar date and time of day.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct DateTime {
    /// Year.
    pub year: i32,
    /// Month 1..=12.
    pub month: u32,
    /// Day of month.
    pub day: u32,
    /// Hour 0..=23.
    pub hour: u32,
    /// Minute 0..=59.
    pub minute: u32,
}

const MONTHS: [&str; 12] =
    ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];

/// English month name.
pub fn month_name(month: u32) -> &'static str {
    MONTHS[(month.clamp(1, 12) - 1) as usize]
}

/// The calendar date of a day number counted from 1970-01-01 (proleptic Gregorian, UTC).
pub fn civil_from_days(days: i64) -> (i32, u32, u32) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let year = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    ((year + i64::from(month <= 2)) as i32, month, day)
}

/// The day number (counted from 1970-01-01) of a calendar date; the opposite of [`civil_from_days`].
pub fn days_from_civil(year: i32, month: u32, day: u32) -> i64 {
    let year = i64::from(year) - i64::from(month <= 2);
    let era = year.div_euclid(400);
    let yoe = year.rem_euclid(400);
    let mp = i64::from(if month > 2 { month - 3 } else { month + 9 });
    let doy = (153 * mp + 2) / 5 + i64::from(day) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// UTC date and time of `ms` milliseconds since the epoch.
pub fn utc_datetime(ms: i64) -> DateTime {
    let seconds = ms.div_euclid(1000);
    let (year, month, day) = civil_from_days(seconds.div_euclid(86_400));
    let in_day = seconds.rem_euclid(86_400);
    DateTime { year, month, day, hour: (in_day / 3600) as u32, minute: (in_day % 3600 / 60) as u32 }
}

/// The time on the wall clock of this PC (its time zone and daylight saving) for `ms`.
pub fn local_datetime(ms: i64) -> DateTime {
    let ticks = (ms as i128 * 10_000 + 116_444_736_000_000_000i128).clamp(0, i64::MAX as i128) as u64;
    let file_time = FILETIME { dwLowDateTime: ticks as u32, dwHighDateTime: (ticks >> 32) as u32 };
    let mut utc = SYSTEMTIME::default();
    let mut local = SYSTEMTIME::default();
    // SAFETY: plain Win32 calls with valid pointers to local values.
    let converted = unsafe {
        FileTimeToSystemTime(&file_time, &mut utc).is_ok()
            && SystemTimeToTzSpecificLocalTime(None, &utc, &mut local).is_ok()
    };
    if !converted {
        return utc_datetime(ms);
    }
    DateTime {
        year: i32::from(local.wYear),
        month: u32::from(local.wMonth),
        day: u32::from(local.wDay),
        hour: u32::from(local.wHour),
        minute: u32::from(local.wMinute),
    }
}

/// Milliseconds this PC's clock is ahead of UTC at the moment `utc_ms` (its time zone and daylight
/// saving), in whole minutes.
fn local_offset_ms(utc_ms: i64) -> i64 {
    let local = local_datetime(utc_ms);
    let wall = (days_from_civil(local.year, local.month, local.day) * 24 * 60 + i64::from(local.hour) * 60 + i64::from(local.minute)) * 60_000;
    wall - utc_ms.div_euclid(60_000) * 60_000
}

/// The moment (UTC milliseconds) at which a clock on this PC showed `wall_ms`, which is the date and
/// time on the clock read as if it were UTC. Camera pictures carry no time zone, so this is the best
/// guess for when one was taken.
pub fn local_wall_clock_to_utc_ms(wall_ms: i64) -> i64 {
    // The offset depends on the answer (daylight saving), so settle on it in two steps.
    let first = wall_ms - local_offset_ms(wall_ms);
    wall_ms - local_offset_ms(first)
}

/// "March 2025", or "Unknown date" for a missing date.
pub fn month_heading(ms: i64) -> String {
    if ms <= 0 {
        return "Unknown date".into();
    }
    let d = local_datetime(ms);
    format!("{} {}", month_name(d.month), d.year)
}

/// "12 March 2025, 14:05", or "Unknown date".
pub fn full_date(ms: i64) -> String {
    if ms <= 0 {
        return "Unknown date".into();
    }
    let d = local_datetime(ms);
    format!("{} {} {}, {:02}:{:02}", d.day, month_name(d.month), d.year, d.hour, d.minute)
}

/// "1.4 MB".
pub fn human_size(bytes: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut value = bytes as f64;
    let mut unit = 0;
    while value >= 1024.0 && unit < UNITS.len() - 1 {
        value /= 1024.0;
        unit += 1;
    }
    if unit == 0 { format!("{bytes} B") } else { format!("{value:.1} {}", UNITS[unit]) }
}

/// "1:05" or "1:02:03".
pub fn clock(seconds: f64) -> String {
    let total = seconds.max(0.0).round() as u64;
    let (h, m, s) = (total / 3600, total % 3600 / 60, total % 60);
    if h > 0 { format!("{h}:{m:02}:{s:02}") } else { format!("{m}:{s:02}") }
}

/// A file name that is safe to create on Windows.
pub fn safe_file_name(name: &str) -> String {
    let cleaned: String = name
        .chars()
        .map(|c| if c.is_control() || r#"<>:"/\|?*"#.contains(c) { '_' } else { c })
        .collect();
    let cleaned = cleaned.trim().trim_end_matches('.').to_owned();
    let stem = cleaned.split('.').next().unwrap_or("").to_ascii_uppercase();
    let reserved = matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL")
        || (stem.len() == 4 && (stem.starts_with("COM") || stem.starts_with("LPT")) && stem.as_bytes()[3].is_ascii_digit());
    if cleaned.is_empty() || reserved { format!("file_{cleaned}") } else { cleaned }
}

/// Creates a new file called `wanted` in `folder` and never replaces one that exists: when the
/// name is taken the file becomes `name (2).ext`, `name (3).ext` and so on.
///
/// The name is made safe for Windows first. Creating the file and checking that it did not exist
/// is one step, so two saves can never end up writing to the same file.
pub fn create_unique(folder: &Path, wanted: &str) -> std::io::Result<(File, PathBuf)> {
    let name = safe_file_name(wanted);
    // The extension starts at the last dot, but a leading dot (".hidden") is part of the name.
    let (stem, extension) = match name.rfind('.') {
        Some(dot) if dot > 0 => (&name[..dot], &name[dot..]),
        _ => (name.as_str(), ""),
    };
    for number in 1..=10_000u32 {
        let candidate = if number == 1 { name.clone() } else { format!("{stem} ({number}){extension}") };
        let path = folder.join(candidate);
        match OpenOptions::new().write(true).create_new(true).open(&path) {
            Ok(file) => return Ok((file, path)),
            Err(error) if error.kind() == ErrorKind::AlreadyExists => {}
            Err(error) => return Err(error),
        }
    }
    Err(std::io::Error::new(ErrorKind::AlreadyExists, "too many files with this name are already in the folder"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dates_match_known_values() {
        assert_eq!(utc_datetime(0), DateTime { year: 1970, month: 1, day: 1, hour: 0, minute: 0 });
        // 2025-03-01 10:00 UTC, the start of the demo vault's timeline.
        assert_eq!(
            utc_datetime(1_740_823_200_000),
            DateTime { year: 2025, month: 3, day: 1, hour: 10, minute: 0 }
        );
        // Leap day, and a date before the epoch.
        assert_eq!(utc_datetime(1_709_210_096_000).day, 29);
        assert_eq!(utc_datetime(-86_400_000), DateTime { year: 1969, month: 12, day: 31, hour: 0, minute: 0 });
        let local = local_datetime(1_740_823_200_000);
        assert!((2025..=2025).contains(&local.year));
    }

    #[test]
    fn calendar_arithmetic_runs_both_ways() {
        for days in [-800_000i64, -719_468, -1, 0, 59, 60, 11_016, 20_147, 20_148, 60_000] {
            let (y, m, d) = civil_from_days(days);
            assert_eq!(days_from_civil(y, m, d), days, "{y}-{m}-{d}");
        }
        assert_eq!(days_from_civil(1970, 1, 1), 0);
        assert_eq!(days_from_civil(2000, 3, 1), 11_017);
    }

    #[test]
    fn a_wall_clock_time_maps_back_to_the_same_wall_clock_time() {
        // Whatever this PC's time zone is, converting to UTC and showing it locally gives the
        // original wall clock again (checked on a winter and a summer date).
        for (y, mo, d, h, mi) in [(2025, 1, 15, 10, 30), (2025, 7, 15, 22, 5), (2020, 2, 29, 0, 0)] {
            let wall = (days_from_civil(y, mo, d) * 24 * 60 + i64::from(h) * 60 + i64::from(mi)) * 60_000;
            let shown = local_datetime(local_wall_clock_to_utc_ms(wall));
            assert_eq!(shown, DateTime { year: y, month: mo, day: d, hour: h, minute: mi });
        }
    }

    #[test]
    fn formatting() {
        assert_eq!(human_size(512), "512 B");
        assert_eq!(human_size(1536), "1.5 KB");
        assert_eq!(human_size(5 * 1024 * 1024 * 1024), "5.0 GB");
        assert_eq!(clock(65.4), "1:05");
        assert_eq!(clock(3723.0), "1:02:03");
        assert_eq!(month_heading(0), "Unknown date");
    }

    #[test]
    fn only_secure_web_addresses_are_opened() {
        assert!(is_web_address("https://my.telegram.org/apps"));
        assert!(!is_web_address("http://my.telegram.org/apps"));
        assert!(!is_web_address("https://"));
        assert!(!is_web_address("file:///C:/Windows/System32/calc.exe"));
        assert!(!is_web_address("calc.exe"));
        assert!(!is_web_address("https://example.com/a b"));
        assert!(!is_web_address("https://example.com/\r\nx"));
        assert!(!open_web_page("calc.exe"));
    }

    #[test]
    fn saving_never_replaces_an_existing_file() {
        let dir = std::env::temp_dir().join(format!("cg-unique-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("IMG_1.jpg"), b"mine").unwrap();

        let (_, first) = create_unique(&dir, "IMG_1.jpg").unwrap();
        let (_, second) = create_unique(&dir, "img_1.JPG").unwrap();
        let (_, third) = create_unique(&dir, "IMG_1.jpg").unwrap();
        assert_eq!(first.file_name().unwrap(), "IMG_1 (2).jpg");
        // Windows ignores case, so "IMG_1 (2).jpg" is already taken for this one too.
        assert_eq!(second.file_name().unwrap(), "img_1 (3).JPG");
        assert_eq!(third.file_name().unwrap(), "IMG_1 (4).jpg");
        assert_eq!(std::fs::read(dir.join("IMG_1.jpg")).unwrap(), b"mine", "the original was not touched");

        // A name with no extension, a hidden-style name, and one Windows would refuse.
        assert_eq!(create_unique(&dir, "notes").unwrap().1.file_name().unwrap(), "notes");
        assert_eq!(create_unique(&dir, "notes").unwrap().1.file_name().unwrap(), "notes (2)");
        assert_eq!(create_unique(&dir, ".hidden").unwrap().1.file_name().unwrap(), ".hidden");
        assert_eq!(create_unique(&dir, ".hidden").unwrap().1.file_name().unwrap(), ".hidden (2)");
        assert_eq!(create_unique(&dir, "a/b:c.png").unwrap().1.file_name().unwrap(), "a_b_c.png");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn file_names_are_made_safe() {
        assert_eq!(safe_file_name("a/b:c?.jpg"), "a_b_c_.jpg");
        assert_eq!(safe_file_name("CON.txt"), "file_CON.txt");
        assert_eq!(safe_file_name("..."), "file_");
        assert_eq!(safe_file_name("IMG_0001.jpg"), "IMG_0001.jpg");
    }
}
