//! Export of the listening history (our own JSONL format and a plain CSV) and the re-import
//! of the JSONL format.

use std::io::{self, Write};

use serde_json::Value;

use super::{ImportFormat, ParsedFile};
use crate::listens::Listen;
use crate::listens::time::civil_from_days;

/// One compact JSON line per listen, identical to the on-disk store format (keeps `Id`, so metadata round-trips).
pub fn export_jsonl<'a>(
    listens: impl Iterator<Item = &'a Listen>,
    w: &mut impl Write,
) -> io::Result<usize> {
    let mut n = 0;
    for l in listens {
        serde_json::to_writer(&mut *w, l).map_err(io::Error::other)?;
        w.write_all(b"\n")?;
        n += 1;
    }
    Ok(n)
}

fn iso_utc(ts_ms: i64) -> String {
    let secs = ts_ms.div_euclid(1000);
    let (y, m, d) = civil_from_days(secs.div_euclid(86_400));
    let sod = secs.rem_euclid(86_400);
    format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}Z",
        sod / 3600,
        sod % 3600 / 60,
        sod % 60
    )
}

fn quote(s: &str) -> String {
    if s.contains([',', '"', '\r', '\n']) {
        format!("\"{}\"", s.replace('"', "\"\""))
    } else {
        s.to_string()
    }
}

/// RFC-4180 CSV (CRLF line ends) for spreadsheets.
pub fn export_csv<'a>(
    listens: impl Iterator<Item = &'a Listen>,
    w: &mut impl Write,
) -> io::Result<usize> {
    w.write_all(b"timestamp_utc,ms_played,artist,title,album,duration_ms,source,local_path\r\n")?;
    let mut n = 0;
    for l in listens {
        write!(
            w,
            "{},{},{},{},{},{},{},{}\r\n",
            iso_utc(l.ts),
            l.ms,
            quote(&l.artist),
            quote(&l.title),
            quote(&l.album),
            l.dur,
            quote(l.src.label()),
            quote(l.id.as_deref().unwrap_or(""))
        )?;
        n += 1;
    }
    Ok(n)
}

/// Re-import of [`export_jsonl`] output. Metadata round-trips; `Id` (a path that may belong to
/// another machine) is dropped here and local ids are re-linked afterwards by matching on
/// title/artist.
pub(super) fn parse_own(items: &[Value]) -> ParsedFile {
    let mut listens = Vec::new();
    let mut skipped = 0;
    for v in items {
        match serde_json::from_value::<Listen>(v.clone()) {
            Ok(mut l) if !l.title.is_empty() => {
                l.id = None;
                listens.push(l);
            }
            _ => skipped += 1,
        }
    }
    ParsedFile {
        format: ImportFormat::Azurose,
        listens,
        skipped,
    }
}
