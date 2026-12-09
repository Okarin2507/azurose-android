//! Local-time calendar math without a date/time crate.
//!
//! The UTC offset comes from libc `localtime_r` (so `TZ` is respected); everything else is
//! pure integer arithmetic (Howard Hinnant's civil-date algorithms).

/// Seconds east of UTC for the local zone at `ts_ms` (0 on failure or non-unix).
#[cfg(unix)]
pub fn local_offset_secs(ts_ms: i64) -> i64 {
    use std::sync::Once;
    unsafe extern "C" {
        fn tzset();
    }
    static TZ_INIT: Once = Once::new();
    // SAFETY: `tzset` takes no arguments and is guarded to run once.
    TZ_INIT.call_once(|| unsafe { tzset() });
    let t = ts_ms.div_euclid(1000) as libc::time_t;
    // SAFETY: `tm` is plain data; `localtime_r` only writes into it.
    let mut tm: libc::tm = unsafe { std::mem::zeroed() };
    let r = unsafe { libc::localtime_r(&t, &mut tm) };
    if r.is_null() { 0 } else { tm.tm_gmtoff as i64 }
}

#[cfg(not(unix))]
pub fn local_offset_secs(_ts_ms: i64) -> i64 {
    0
}

/// Days since 1970-01-01 for a proleptic Gregorian date.
pub fn days_from_civil(y: i32, m: u32, d: u32) -> i64 {
    let y = y as i64 - if m <= 2 { 1 } else { 0 };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (m as i64 + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d as i64 - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

/// Inverse of [`days_from_civil`]: `(year, month 1-12, day 1-31)`.
pub fn civil_from_days(z: i64) -> (i32, u32, u32) {
    let z = z + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    ((y + if m <= 2 { 1 } else { 0 }) as i32, m, d)
}

fn is_leap(y: i32) -> bool {
    (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
}

pub fn days_in_month(y: i32, m: u32) -> u32 {
    match m {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        _ => {
            if is_leap(y) {
                29
            } else {
                28
            }
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct LocalDateTime {
    pub year: i32,
    /// 1-12
    pub month: u32,
    pub day: u32,
    pub hour: u32,
    pub minute: u32,
    /// 0 = Monday
    pub weekday: u32,
}

pub fn to_local(ts_ms: i64) -> LocalDateTime {
    let secs = ts_ms
        .div_euclid(1000)
        .saturating_add(local_offset_secs(ts_ms));
    let days = secs.div_euclid(86_400);
    let sod = secs.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    LocalDateTime {
        year,
        month,
        day,
        hour: (sod / 3600) as u32,
        minute: ((sod % 3600) / 60) as u32,
        weekday: (days + 3).rem_euclid(7) as u32,
    }
}

/// Days since the epoch of the local calendar day containing `ts_ms`.
pub fn local_day_number(ts_ms: i64) -> i64 {
    ts_ms
        .div_euclid(1000)
        .saturating_add(local_offset_secs(ts_ms))
        .div_euclid(86_400)
}

/// Epoch ms of local midnight at the start of the given date. Month 13 means January of the
/// next year (and so on).
pub fn local_midnight_ms(year: i32, month: u32, day: u32) -> i64 {
    let month0 = month.max(1) - 1;
    let year = year + (month0 / 12) as i32;
    let month = month0 % 12 + 1;
    let base = days_from_civil(year, month, day.max(1)) * 86_400_000;
    let guess = base - local_offset_secs(base) * 1000;
    base - local_offset_secs(guess) * 1000
}

/// `[start, end)` of a local calendar month.
pub fn month_bounds(year: i32, month: u32) -> (i64, i64) {
    (
        local_midnight_ms(year, month, 1),
        local_midnight_ms(year, month + 1, 1),
    )
}

/// `[start, end)` of a local calendar year.
pub fn year_bounds(year: i32) -> (i64, i64) {
    (
        local_midnight_ms(year, 1, 1),
        local_midnight_ms(year + 1, 1, 1),
    )
}

fn digits(b: &[u8]) -> Option<i64> {
    if b.is_empty() || !b.iter().all(u8::is_ascii_digit) {
        return None;
    }
    let mut v = 0i64;
    for &c in b {
        v = v * 10 + (c - b'0') as i64;
    }
    Some(v)
}

fn valid_date(y: i64, m: i64, d: i64) -> bool {
    (1..=12).contains(&m) && d >= 1 && d <= days_in_month(y as i32, m as u32) as i64
}

/// Parses ISO-8601 / RFC 3339-ish timestamps into ms since the epoch (UTC). A missing zone
/// means UTC.
pub fn parse_iso8601(s: &str) -> Option<i64> {
    let b = s.trim().as_bytes();
    if b.len() < 10 || b[4] != b'-' || b[7] != b'-' {
        return None;
    }
    let y = digits(&b[0..4])?;
    let mo = digits(&b[5..7])?;
    let d = digits(&b[8..10])?;
    if !valid_date(y, mo, d) || !(1970..=9999).contains(&y) {
        return None;
    }
    let (mut h, mut mi, mut sec, mut ms) = (0i64, 0i64, 0i64, 0i64);
    let mut offset_secs = 0i64;
    let mut i = 10;
    if i < b.len() {
        if b[i] != b'T' && b[i] != b't' && b[i] != b' ' {
            return None;
        }
        i += 1;
        if b.len() < i + 5 || b[i + 2] != b':' {
            return None;
        }
        h = digits(&b[i..i + 2])?;
        mi = digits(&b[i + 3..i + 5])?;
        i += 5;
        if i < b.len() && b[i] == b':' {
            if b.len() < i + 3 {
                return None;
            }
            sec = digits(&b[i + 1..i + 3])?;
            i += 3;
            if i < b.len() && (b[i] == b'.' || b[i] == b',') {
                let st = i + 1;
                let mut e = st;
                while e < b.len() && b[e].is_ascii_digit() {
                    e += 1;
                }
                if e == st {
                    return None;
                }
                let mut frac = 0i64;
                for k in 0..3 {
                    frac = frac * 10
                        + b.get(st + k)
                            .filter(|_| st + k < e)
                            .map_or(0, |c| (c - b'0') as i64);
                }
                ms = frac;
                i = e;
            }
        }
        if h > 23 || mi > 59 || sec > 60 {
            return None;
        }
        // zone
        let rest = &b[i..];
        let rest = if rest.first() == Some(&b' ') {
            &rest[1..]
        } else {
            rest
        };
        match rest.first() {
            None => {}
            Some(b'Z') | Some(b'z') if rest.len() == 1 => {}
            Some(&sign @ (b'+' | b'-')) => {
                let z = &rest[1..];
                let (zh, zm) = match z.len() {
                    2 => (digits(z)?, 0),
                    4 => (digits(&z[..2])?, digits(&z[2..])?),
                    5 if z[2] == b':' => (digits(&z[..2])?, digits(&z[3..])?),
                    _ => return None,
                };
                if zh > 23 || zm > 59 {
                    return None;
                }
                let o = zh * 3600 + zm * 60;
                offset_secs = if sign == b'+' { o } else { -o };
            }
            _ => return None,
        }
    }
    let days = days_from_civil(y as i32, mo as u32, d as u32);
    Some(((days * 86_400 + h * 3600 + mi * 60 + sec - offset_secs) * 1000) + ms)
}

/// Last.fm web-export dates: `31 Jan 2024 12:34` or `31 Jan 2024, 12:34` (UTC).
pub fn parse_lastfm_date(s: &str) -> Option<i64> {
    let cleaned = s.replace(',', " ");
    let mut it = cleaned.split_whitespace();
    let d = it.next()?.parse::<i64>().ok()?;
    let mon = it.next()?.to_ascii_lowercase();
    let y = it.next()?.parse::<i64>().ok()?;
    let time = it.next()?;
    if it.next().is_some() {
        return None;
    }
    let m = (1..=12u32).find(|&m| {
        let a = month_abbr(m).to_ascii_lowercase();
        mon == a || (mon.len() > 3 && mon.starts_with(&a))
    })? as i64;
    if !valid_date(y, m, d) || !(1970..=9999).contains(&y) {
        return None;
    }
    let mut p = time.split(':');
    let h = p.next()?.parse::<i64>().ok()?;
    let mi = p.next()?.parse::<i64>().ok()?;
    let sec = match p.next() {
        Some(x) => x.parse::<i64>().ok()?,
        None => 0,
    };
    if p.next().is_some()
        || !(0..24).contains(&h)
        || !(0..60).contains(&mi)
        || !(0..61).contains(&sec)
    {
        return None;
    }
    Some((days_from_civil(y as i32, m as u32, d as u32) * 86_400 + h * 3600 + mi * 60 + sec) * 1000)
}

pub fn month_key(year: i32, month: u32) -> String {
    format!("{year:04}-{month:02}")
}

pub fn month_name(month: u32) -> &'static str {
    const N: [&str; 12] = [
        "January",
        "February",
        "March",
        "April",
        "May",
        "June",
        "July",
        "August",
        "September",
        "October",
        "November",
        "December",
    ];
    N[(month.clamp(1, 12) - 1) as usize]
}

pub fn month_abbr(month: u32) -> &'static str {
    const N: [&str; 12] = [
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    ];
    N[(month.clamp(1, 12) - 1) as usize]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn civil_round_trip() {
        assert_eq!(days_from_civil(1970, 1, 1), 0);
        assert_eq!(days_from_civil(2000, 3, 1), 11_017);
        assert_eq!(civil_from_days(0), (1970, 1, 1));
        for z in (-800_000..800_000).step_by(37) {
            let (y, m, d) = civil_from_days(z);
            assert_eq!(days_from_civil(y, m, d), z);
        }
        assert_eq!(civil_from_days(days_from_civil(2024, 2, 29)), (2024, 2, 29));
    }

    #[test]
    fn parses_iso_variants() {
        let base = 1_706_704_496_000; // 2024-01-31T12:34:56Z
        assert_eq!(parse_iso8601("2024-01-31T12:34:56Z"), Some(base));
        assert_eq!(parse_iso8601("2024-01-31 12:34:56"), Some(base));
        assert_eq!(parse_iso8601("2024-01-31T12:34:56.789Z"), Some(base + 789));
        assert_eq!(
            parse_iso8601("2024-01-31T12:34:56.789123Z"),
            Some(base + 789)
        );
        assert_eq!(parse_iso8601("2024-01-31T19:34:56+07:00"), Some(base));
        assert_eq!(parse_iso8601("2024-01-31T07:34:56-0500"), Some(base));
        assert_eq!(parse_iso8601("2024-01-31 12:34"), Some(base - 56_000));
        assert_eq!(
            parse_iso8601("2024-01-31"),
            Some(base - (12 * 3600 + 34 * 60 + 56) * 1000)
        );
    }

    #[test]
    fn rejects_garbage() {
        for s in [
            "",
            "garbage",
            "2024-13-01T00:00:00Z",
            "2024-02-30",
            "2024-01-31T25:00:00Z",
            "2024-01-31X12:00",
            "2024-01-31T12:00:00+99",
        ] {
            assert_eq!(parse_iso8601(s), None, "{s}");
        }
    }

    #[test]
    fn parses_lastfm() {
        let want = 1_706_704_440_000;
        assert_eq!(parse_lastfm_date("31 Jan 2024 12:34"), Some(want));
        assert_eq!(parse_lastfm_date("31 jan 2024, 12:34"), Some(want));
        assert_eq!(parse_lastfm_date("31 Foo 2024, 12:34"), None);
        assert_eq!(parse_lastfm_date("nope"), None);
    }

    #[test]
    fn local_midnight_invariants() {
        for (y, m, d) in [(2024, 2, 29), (2024, 3, 10), (2024, 10, 27), (2026, 12, 31)] {
            let ms = local_midnight_ms(y, m, d);
            let l = to_local(ms);
            assert_eq!(
                (l.year, l.month, l.day, l.hour),
                (y, m, d, 0),
                "{y}-{m}-{d}"
            );
        }
        assert_eq!(
            local_midnight_ms(2024, 13, 1),
            local_midnight_ms(2025, 1, 1)
        );
        let (s, e) = month_bounds(2024, 12);
        assert_eq!(e, local_midnight_ms(2025, 1, 1));
        assert!(e > s);
        let (ys, ye) = year_bounds(2024);
        assert_eq!(ys, local_midnight_ms(2024, 1, 1));
        assert_eq!(ye, local_midnight_ms(2025, 1, 1));
        assert_eq!(
            local_day_number(local_midnight_ms(2024, 5, 6)),
            days_from_civil(2024, 5, 6)
        );
    }

    #[test]
    fn weekday_and_names() {
        // 2024-01-01 was a Monday.
        let l = to_local(local_midnight_ms(2024, 1, 1) + 3_600_000 * 12);
        assert_eq!(l.weekday, 0);
        assert_eq!(month_key(2026, 3), "2026-03");
        assert_eq!(month_name(11), "November");
        assert_eq!(month_abbr(1), "Jan");
    }

    #[test]
    fn absurd_years_are_rejected() {
        assert_eq!(parse_iso8601("0001-01-01T00:00:00Z"), None);
        assert_eq!(parse_iso8601("1969-12-31T23:59:59Z"), None);
        assert!(parse_iso8601("9999-12-31T00:00:00Z").is_some());
        assert_eq!(parse_lastfm_date("1 Jan 1800 10:00"), None);
        assert_eq!(parse_lastfm_date("1 Jan 99999 10:00"), None);
        assert!(parse_lastfm_date("1 Jan 2024 10:00").is_some());
    }
}
