//! On-disk listen history: `<app_dir>/listens/<year>.jsonl`, one JSON object per line.

use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

use super::{Listen, ListenSource, norm_key, time};
use crate::models::split_artists;
use crate::paths::CoverPaths;

/// Window within which the same song from two different sources counts as one listen.
const CROSS_SOURCE_WINDOW_MS: i64 = 300_000;
/// Window within which the same song from the same source counts as one listen.
const SAME_SOURCE_WINDOW_MS: i64 = 1_000;

#[derive(Debug, Clone, Default)]
pub struct ListenStore {
    /// Keyed by **UTC** calendar year (so a file never moves with the machine's time zone);
    /// each Vec is sorted by `ts`.
    years: BTreeMap<i32, Vec<Listen>>,
    /// Per year: valid-JSON lines that did not parse as a [`Listen`] (e.g. an unknown `Src`
    /// written by a newer build). They are written back verbatim by `save_years`.
    raw: BTreeMap<i32, Vec<String>>,
    /// Years whose file could not be read (I/O error); `save_years` never rewrites them.
    poisoned: BTreeSet<i32>,
    version: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct MergeReport {
    pub added: usize,
    pub duplicates: usize,
    /// Years whose files need rewriting.
    pub years: Vec<i32>,
}

/// Store bucket (and file name) of a timestamp: the UTC calendar year.
fn year_of(ts: i64) -> i32 {
    time::civil_from_days(ts.div_euclid(86_400_000)).0
}

fn first_artist_key(artist: &str) -> String {
    match split_artists(artist).first() {
        Some(first) => norm_key(first),
        None => norm_key(artist),
    }
}

/// One year file's bytes: a JSON line per listen, then lines this build could not parse.
fn year_lines(listens: &[Listen], raw: &[String]) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::with_capacity(listens.len() * 120);
    for l in listens {
        serde_json::to_writer(&mut bytes, l).map_err(io::Error::other)?;
        bytes.push(b'\n');
    }
    for r in raw {
        bytes.extend_from_slice(r.as_bytes());
        bytes.push(b'\n');
    }
    Ok(bytes)
}

/// Parses one year file's text (a JSONL backup entry or an on-disk file): `(listens, unparsed
/// valid-JSON lines, torn/garbage lines dropped)`.
pub fn parse_year_lines(text: &str) -> (Vec<Listen>, Vec<String>, usize) {
    let mut listens = Vec::new();
    let mut raw = Vec::new();
    let mut dropped = 0;
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() {
            continue;
        }
        match serde_json::from_str::<Listen>(line) {
            Ok(l) => listens.push(l),
            Err(_) => {
                if serde_json::from_str::<serde::de::IgnoredAny>(line).is_ok() {
                    raw.push(line.to_owned());
                } else {
                    dropped += 1;
                }
            }
        }
    }
    (listens, raw, dropped)
}

fn year_file(dir: &Path, year: i32) -> PathBuf {
    dir.join(format!("{year}.jsonl"))
}

fn year_backup(dir: &Path, year: i32) -> PathBuf {
    dir.join(format!("{year}.jsonl.bak"))
}

impl ListenStore {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn dir() -> PathBuf {
        CoverPaths::app_dir().join("listens")
    }

    pub fn load() -> Self {
        Self::load_from(&Self::dir())
    }

    pub fn load_from(dir: &Path) -> Self {
        let mut store = Self::new();
        let Ok(rd) = fs::read_dir(dir) else {
            return store;
        };
        for entry in rd.flatten() {
            let path = entry.path();
            // Only `<digits>.jsonl`; `.bak` / `.tmp` siblings are ignored.
            let Some(file_year) = path
                .file_name()
                .and_then(|n| n.to_str())
                .and_then(|n| n.strip_suffix(".jsonl"))
                .filter(|stem| !stem.is_empty() && stem.bytes().all(|b| b.is_ascii_digit()))
                .and_then(|stem| stem.parse::<i32>().ok())
            else {
                continue;
            };
            let bytes = match fs::read(&path) {
                Ok(b) => b,
                Err(e) => {
                    if e.kind() != io::ErrorKind::NotFound {
                        crate::error_log::write("listens", &format!("cannot read {}: {e}", path.display()));
                        store.poisoned.insert(file_year);
                    }
                    continue;
                }
            };
            // Lossy: a torn multi-byte tail must not discard the whole file.
            let text = String::from_utf8_lossy(&bytes);
            for line in text.lines() {
                let line = line.trim();
                if line.is_empty() {
                    continue;
                }
                match serde_json::from_str::<Listen>(line) {
                    // Re-bucketed by its own (UTC) year.
                    Ok(l) => store.years.entry(year_of(l.ts)).or_default().push(l),
                    // Well-formed JSON we cannot model (newer build): keep it verbatim.
                    // Torn / garbage fragments are not valid JSON and are dropped.
                    Err(_) => {
                        if serde_json::from_str::<serde::de::IgnoredAny>(line).is_ok() {
                            store
                                .raw
                                .entry(file_year)
                                .or_default()
                                .push(line.to_string());
                        }
                    }
                }
            }
        }
        for v in store.years.values_mut() {
            v.sort_by_key(|l| l.ts);
        }
        store
    }

    pub fn len(&self) -> usize {
        self.years.values().map(Vec::len).sum()
    }

    pub fn is_empty(&self) -> bool {
        self.years.values().all(Vec::is_empty)
    }

    /// Bumped on every mutation (cache invalidation for summaries).
    pub fn version(&self) -> u64 {
        self.version
    }

    pub fn first_ts(&self) -> Option<i64> {
        self.years.values().find_map(|v| v.first()).map(|l| l.ts)
    }

    pub fn last_ts(&self) -> Option<i64> {
        self.years
            .values()
            .rev()
            .find_map(|v| v.last())
            .map(|l| l.ts)
    }

    pub fn iter(&self) -> impl Iterator<Item = &Listen> {
        self.years.values().flat_map(|v| v.iter())
    }

    /// Listens with `from_ms <= ts < to_ms`, chronological.
    pub fn range(&self, from_ms: i64, to_ms: i64) -> impl Iterator<Item = &Listen> {
        self.years.values().flat_map(move |v| {
            let s = v.partition_point(|l| l.ts < from_ms);
            let e = v.partition_point(|l| l.ts < to_ms).max(s);
            v[s..e].iter()
        })
    }

    /// Inserts a listen keeping order; returns its year.
    pub fn push_local(&mut self, listen: Listen) -> i32 {
        let year = year_of(listen.ts);
        let v = self.years.entry(year).or_default();
        let pos = v.partition_point(|l| l.ts <= listen.ts);
        v.insert(pos, listen);
        self.version += 1;
        year
    }

    /// Appends one JSON line to the listen's year file.
    pub fn append_to_disk(dir: &Path, listen: &Listen) -> io::Result<()> {
        fs::create_dir_all(dir)?;
        let mut line = serde_json::to_vec(listen).map_err(io::Error::other)?;
        line.push(b'\n');
        let mut f = fs::OpenOptions::new()
            .create(true)
            .read(true)
            .append(true)
            .open(year_file(dir, year_of(listen.ts)))?;
        // A torn tail (no trailing newline) must not glue onto the new line.
        let len = f.metadata()?.len();
        if len > 0 {
            let mut last = [0u8; 1];
            f.seek(SeekFrom::Start(len - 1))?;
            f.read_exact(&mut last)?;
            if last[0] != b'\n' {
                line.insert(0, b'\n');
            }
        }
        // Append mode always writes at the end, whatever the seek position.
        f.write_all(&line)
    }

    /// Existing listens in `[lo, hi]` as `(year, index)`.
    fn window(&self, lo: i64, hi: i64) -> Vec<(i32, usize)> {
        let mut out = Vec::new();
        for (&y, v) in self.years.range(year_of(lo)..=year_of(hi)) {
            let s = v.partition_point(|l| l.ts < lo);
            for (i, l) in v[s..].iter().enumerate() {
                if l.ts > hi {
                    break;
                }
                out.push((y, s + i));
            }
        }
        out
    }

    /// Merges `incoming`, skipping listens already present.
    ///
    /// Same source and same song within 1 s is always a duplicate (idempotent re-import).
    /// Across sources (within 5 min) the match is one-to-one: each existing or already
    /// accepted listen absorbs at most one incoming listen per call, the nearest in time.
    pub fn merge(&mut self, mut incoming: Vec<Listen>) -> MergeReport {
        incoming.sort_by_key(|l| l.ts);
        let mut report = MergeReport::default();
        let mut touched: Vec<i32> = Vec::new();
        // Accepted from this batch, chronological: (listen, title key, artist key, absorbed).
        let mut accepted: Vec<(Listen, String, String, bool)> = Vec::new();
        // Existing listens already absorbed by a cross-source match in this call.
        let mut absorbed: BTreeSet<(i32, usize)> = BTreeSet::new();
        let mut id_patches: Vec<(i32, usize, String)> = Vec::new();

        for l in incoming {
            let tk = norm_key(&l.title);
            let ak = first_artist_key(&l.artist);
            let matches = |o: &Listen, otk: &str, oak: &str| -> bool {
                otk == tk && oak == ak && o.ts.abs_diff(l.ts) <= CROSS_SOURCE_WINDOW_MS as u64
            };
            let same_src = |o: &Listen| o.src == l.src;
            let same_src_dup = |o: &Listen| o.ts.abs_diff(l.ts) < SAME_SOURCE_WINDOW_MS as u64;

            enum Hit {
                SameSource,
                Accepted(usize),
                Existing(i32, usize),
            }
            let mut hit: Option<Hit> = None;
            // Nearest unabsorbed cross-source candidate: (|delta|, hit).
            let mut best: Option<(u64, Hit)> = None;

            // Within the batch (scan backwards while inside the widest window).
            for (idx, (o, otk, oak, taken)) in accepted.iter().enumerate().rev() {
                if l.ts.saturating_sub(o.ts) > CROSS_SOURCE_WINDOW_MS {
                    break;
                }
                if !matches(o, otk, oak) {
                    continue;
                }
                if same_src(o) {
                    if same_src_dup(o) {
                        hit = Some(Hit::SameSource);
                        break;
                    }
                } else if !*taken {
                    let d = o.ts.abs_diff(l.ts);
                    if best.as_ref().is_none_or(|(bd, _)| d < *bd) {
                        best = Some((d, Hit::Accepted(idx)));
                    }
                }
            }
            if hit.is_none() {
                for (y, i) in self.window(
                    l.ts.saturating_sub(CROSS_SOURCE_WINDOW_MS),
                    l.ts.saturating_add(CROSS_SOURCE_WINDOW_MS),
                ) {
                    let o = &self.years[&y][i];
                    if !matches(o, &norm_key(&o.title), &first_artist_key(&o.artist)) {
                        continue;
                    }
                    if same_src(o) {
                        if same_src_dup(o) {
                            hit = Some(Hit::SameSource);
                            break;
                        }
                    } else if !absorbed.contains(&(y, i)) {
                        let d = o.ts.abs_diff(l.ts);
                        if best.as_ref().is_none_or(|(bd, _)| d < *bd) {
                            best = Some((d, Hit::Existing(y, i)));
                        }
                    }
                }
            }
            let hit = hit.or(best.map(|(_, h)| h));
            match hit {
                None => accepted.push((l, tk, ak, false)),
                Some(h) => {
                    report.duplicates += 1;
                    match h {
                        Hit::SameSource => {}
                        Hit::Accepted(idx) => accepted[idx].3 = true,
                        Hit::Existing(y, i) => {
                            absorbed.insert((y, i));
                            if self.years[&y][i].id.is_none()
                                && let Some(id) = &l.id
                            {
                                id_patches.push((y, i, id.clone()));
                            }
                        }
                    }
                }
            }
        }

        for (y, i, id) in id_patches {
            if let Some(o) = self.years.get_mut(&y).and_then(|v| v.get_mut(i)) {
                o.id = Some(id);
                touched.push(y);
            }
        }
        report.added = accepted.len();
        for (l, ..) in accepted {
            let y = year_of(l.ts);
            self.years.entry(y).or_default().push(l);
            touched.push(y);
        }
        for v in self.years.values_mut() {
            if !v.is_sorted_by_key(|l| l.ts) {
                v.sort_by_key(|l| l.ts);
            }
        }
        touched.sort_unstable();
        touched.dedup();
        report.years = touched;
        if !report.years.is_empty() {
            self.version += 1;
        }
        report
    }

    /// Atomically rewrites the given years' files (keeping one `.jsonl.bak`); a year with no
    /// listens and no preserved unparsed lines has its file removed. Lines this build could
    /// not parse are written back verbatim after the listens. A year whose file could not be
    /// read at load time is never rewritten; the other years are saved and an error is
    /// returned at the end.
    pub fn save_years(&self, dir: &Path, years: &[i32]) -> io::Result<()> {
        let mut skipped: Vec<i32> = Vec::new();
        for &y in years {
            if self.poisoned.contains(&y) {
                crate::error_log::write("listens", &format!("not rewriting {y}.jsonl, it could not be read earlier"));
                skipped.push(y);
                continue;
            }
            let path = year_file(dir, y);
            let listens = self.years.get(&y).map_or(&[][..], Vec::as_slice);
            let raw = self.raw.get(&y).map_or(&[][..], Vec::as_slice);
            if listens.is_empty() && raw.is_empty() {
                match fs::remove_file(&path) {
                    Ok(()) => {}
                    Err(e) if e.kind() == io::ErrorKind::NotFound => {}
                    Err(e) => return Err(e),
                }
                continue;
            }
            let bytes = year_lines(listens, raw)?;
            let bak = year_backup(dir, y);
            fs::create_dir_all(dir)?;
            crate::fsutil::save_with_backup(&path, &bak, &bytes)?;
        }
        if skipped.is_empty() {
            Ok(())
        } else {
            Err(io::Error::other(format!(
                "listen files for {skipped:?} were unreadable and left untouched"
            )))
        }
    }

    /// Every year file as it would be written by [`Self::save_years`] (listens, then the
    /// preserved unparsed lines), for the backup ZIP. Years whose file could not be read are
    /// left out: their contents are unknown.
    pub fn year_files(&self) -> io::Result<Vec<(i32, Vec<u8>)>> {
        let years: BTreeSet<i32> = self.years.keys().chain(self.raw.keys()).copied().collect();
        let mut out = Vec::with_capacity(years.len());
        for y in years {
            if self.poisoned.contains(&y) {
                continue;
            }
            let listens = self.years.get(&y).map_or(&[][..], Vec::as_slice);
            let raw = self.raw.get(&y).map_or(&[][..], Vec::as_slice);
            if listens.is_empty() && raw.is_empty() {
                continue;
            }
            out.push((y, year_lines(listens, raw)?));
        }
        Ok(out)
    }

    /// Drops every listen from `src`; returns the years that changed.
    pub fn remove_source(&mut self, src: ListenSource) -> Vec<i32> {
        let mut touched = Vec::new();
        for (&y, v) in self.years.iter_mut() {
            let before = v.len();
            v.retain(|l| l.src != src);
            if v.len() != before {
                touched.push(y);
            }
        }
        self.years.retain(|_, v| !v.is_empty());
        if !touched.is_empty() {
            self.version += 1;
        }
        touched
    }

    /// Removes every `*.jsonl` file in `dir`, plus their `.jsonl.bak` / `.json.tmp` siblings.
    pub fn clear(dir: &Path) -> io::Result<()> {
        let rd = match fs::read_dir(dir) {
            Ok(rd) => rd,
            Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(e) => return Err(e),
        };
        for entry in rd.flatten() {
            let p = entry.path();
            let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if name.ends_with(".jsonl")
                || name.ends_with(".jsonl.bak")
                || name.ends_with(".json.tmp")
            {
                fs::remove_file(p)?;
            }
        }
        Ok(())
    }

    pub fn clear_memory(&mut self) {
        self.years.clear();
        self.raw.clear();
        self.poisoned.clear();
        self.version += 1;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::TempDir;

    fn at(y: i32, m: u32, d: u32, h: u32) -> i64 {
        time::local_midnight_ms(y, m, d) + h as i64 * 3_600_000 + 1_800_000
    }

    fn l(ts: i64, title: &str, artist: &str, src: ListenSource) -> Listen {
        Listen {
            ts,
            title: title.into(),
            artist: artist.into(),
            src,
            ..Default::default()
        }
    }

    #[test]
    fn merge_with_extreme_timestamps_does_not_overflow() {
        let mut st = ListenStore::new();
        st.merge(vec![l(i64::MAX, "S", "A", ListenSource::Local)]);
        st.merge(vec![l(i64::MIN, "S", "A", ListenSource::Local)]);
        let r = st.merge(vec![l(i64::MAX - 1, "S", "A", ListenSource::Spotify)]);
        assert_eq!(r.added + r.duplicates, 1);
    }

    #[test]
    fn append_and_load_round_trip() {
        let dir = TempDir::new("listens-rt");
        let a = l(at(2024, 5, 1, 10), "Song", "Artist", ListenSource::Local);
        let b = l(at(2025, 1, 2, 10), "Other", "Artist", ListenSource::Local);
        ListenStore::append_to_disk(&dir, &b).unwrap();
        ListenStore::append_to_disk(&dir, &a).unwrap();
        let s = ListenStore::load_from(&dir);
        assert_eq!(s.len(), 2);
        assert_eq!(
            s.iter().cloned().collect::<Vec<_>>(),
            vec![a.clone(), b.clone()]
        );
        assert_eq!(s.first_ts(), Some(a.ts));
        assert_eq!(s.last_ts(), Some(b.ts));
    }

    #[test]
    fn torn_last_line_is_skipped() {
        let dir = TempDir::new("listens-torn");
        let a = l(at(2024, 5, 1, 10), "Song", "Artist", ListenSource::Local);
        ListenStore::append_to_disk(&dir, &a).unwrap();
        let path = year_file(&dir, 2024);
        let mut f = fs::OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(b"\n{\"Ts\":123,\"Title\":\"Tor").unwrap();
        let s = ListenStore::load_from(&dir);
        assert_eq!(s.len(), 1);
    }

    #[test]
    fn merge_is_idempotent_and_dedupes_in_batch() {
        let mut s = ListenStore::new();
        let batch = vec![
            l(at(2024, 5, 1, 10), "Song", "A", ListenSource::Spotify),
            l(at(2024, 5, 1, 11), "Song", "A", ListenSource::Spotify),
            l(at(2024, 5, 1, 11), "SONG", "a", ListenSource::Spotify),
        ];
        let r = s.merge(batch.clone());
        assert_eq!((r.added, r.duplicates), (2, 1));
        assert_eq!(r.years, vec![2024]);
        let r = s.merge(batch);
        assert_eq!((r.added, r.duplicates), (0, 3));
        assert!(r.years.is_empty());
        assert_eq!(s.len(), 2);
    }

    #[test]
    fn cross_source_window_and_id_copy() {
        let mut s = ListenStore::new();
        let t = at(2024, 5, 1, 10);
        s.merge(vec![l(t, "Song", "A & B", ListenSource::LastFm)]);
        let mut sp = l(t + 120_000, "Song", "A", ListenSource::Spotify);
        sp.id = Some("/m/song.flac".into());
        let r = s.merge(vec![sp.clone()]);
        assert_eq!((r.added, r.duplicates), (0, 1));
        assert_eq!(r.years, vec![2024]);
        assert_eq!(s.iter().next().unwrap().id.as_deref(), Some("/m/song.flac"));
        // Outside the window it is a new listen.
        sp.ts = t + 400_000;
        assert_eq!(s.merge(vec![sp]).added, 1);
        // Different song never matches.
        let r = s.merge(vec![l(t, "Else", "A", ListenSource::Spotify)]);
        assert_eq!(r.added, 1);
    }

    #[test]
    fn save_years_removes_empty_year_and_remove_source() {
        let dir = TempDir::new("listens-save");
        let mut s = ListenStore::new();
        s.merge(vec![
            l(at(2023, 5, 1, 10), "S", "A", ListenSource::Spotify),
            l(at(2024, 5, 1, 10), "S", "A", ListenSource::Local),
        ]);
        s.save_years(&dir, &[2023, 2024]).unwrap();
        assert!(year_file(&dir, 2023).exists());
        let touched = s.remove_source(ListenSource::Spotify);
        assert_eq!(touched, vec![2023]);
        s.save_years(&dir, &touched).unwrap();
        assert!(!year_file(&dir, 2023).exists());
        assert!(year_file(&dir, 2024).exists());
        assert_eq!(ListenStore::load_from(&dir).len(), 1);
        ListenStore::clear(&dir).unwrap();
        assert!(!year_file(&dir, 2024).exists());
    }

    #[test]
    fn range_bounds_and_push_local() {
        let mut s = ListenStore::new();
        let ts: Vec<i64> = vec![at(2023, 12, 31, 23), at(2024, 1, 1, 1), at(2024, 6, 1, 1)];
        for (i, &t) in ts.iter().enumerate().rev() {
            s.push_local(l(t, &format!("t{i}"), "A", ListenSource::Local));
        }
        assert_eq!(s.iter().map(|x| x.ts).collect::<Vec<_>>(), ts);
        let r: Vec<i64> = s.range(ts[1], ts[2]).map(|x| x.ts).collect();
        assert_eq!(r, vec![ts[1]]);
        assert_eq!(s.range(i64::MIN, i64::MAX).count(), 3);
        assert_eq!(s.range(ts[2], ts[0]).count(), 0);
        assert!(s.version() >= 3);
    }

    fn utc(y: i32, m: u32, d: u32, h: i64) -> i64 {
        time::days_from_civil(y, m, d) * 86_400_000 + h * 3_600_000
    }

    #[test]
    fn append_after_torn_tail_keeps_new_listen() {
        let dir = TempDir::new("listens-torn-append");
        let a = l(utc(2024, 5, 1, 10), "Song", "Artist", ListenSource::Local);
        let path = year_file(&dir, 2024);
        fs::write(&path, b"{\"Ts\":123,\"Title\":\"Tor").unwrap();
        ListenStore::append_to_disk(&dir, &a).unwrap();
        let s = ListenStore::load_from(&dir);
        assert_eq!(s.iter().cloned().collect::<Vec<_>>(), vec![a]);
    }

    #[test]
    fn year_files_use_utc_year_and_range_crosses_buckets() {
        let dir = TempDir::new("listens-utc");
        let late = l(utc(2023, 12, 31, 23), "A", "X", ListenSource::Local);
        let early = l(utc(2024, 1, 1, 0), "B", "X", ListenSource::Local);
        ListenStore::append_to_disk(&dir, &late).unwrap();
        ListenStore::append_to_disk(&dir, &early).unwrap();
        assert!(year_file(&dir, 2023).exists());
        assert!(year_file(&dir, 2024).exists());
        let s = ListenStore::load_from(&dir);
        // A range spanning the UTC year boundary (any local offset) sees both buckets.
        let r: Vec<i64> = s
            .range(utc(2023, 12, 31, 12), utc(2024, 1, 1, 12))
            .map(|x| x.ts)
            .collect();
        assert_eq!(r, vec![late.ts, early.ts]);
    }

    #[test]
    fn unparsed_lines_survive_rewrite_and_backup_is_kept() {
        let dir = TempDir::new("listens-raw");
        let a = l(utc(2024, 5, 1, 10), "Song", "Artist", ListenSource::Local);
        let future = "{\"Ts\":1714557600000,\"Title\":\"New\",\"Src\":\"tidal\"}";
        let mut text = serde_json::to_string(&a).unwrap();
        text.push('\n');
        text.push_str(future);
        text.push('\n');
        text.push_str("{\"Ts\":5,\"Title\":\"Torn");
        fs::write(year_file(&dir, 2024), &text).unwrap();
        let mut s = ListenStore::load_from(&dir);
        assert_eq!(s.len(), 1);
        let b = l(
            utc(2024, 6, 1, 10),
            "Other",
            "Artist",
            ListenSource::Spotify,
        );
        s.merge(vec![b]);
        s.save_years(&dir, &[2024]).unwrap();
        let out = fs::read_to_string(year_file(&dir, 2024)).unwrap();
        assert!(out.contains(future));
        assert!(!out.contains("Torn"));
        assert!(year_backup(&dir, 2024).exists());
        assert_eq!(ListenStore::load_from(&dir).len(), 2);
        // `.bak` is not loaded as a year file and is removed by clear.
        ListenStore::clear(&dir).unwrap();
        assert!(!year_backup(&dir, 2024).exists());
    }

    #[test]
    fn unreadable_year_is_never_rewritten() {
        let dir = TempDir::new("listens-poison");
        // A directory named like a year file makes `fs::read` fail with a non-NotFound error.
        fs::create_dir_all(year_file(&dir, 2022)).unwrap();
        let mut s = ListenStore::load_from(&dir);
        s.merge(vec![l(utc(2022, 3, 1, 1), "S", "A", ListenSource::Local)]);
        assert!(s.save_years(&dir, &[2022]).is_err());
        assert!(year_file(&dir, 2022).is_dir());
    }

    #[test]
    fn cross_source_match_is_one_to_one() {
        let mut s = ListenStore::new();
        let t = utc(2024, 5, 1, 10);
        s.merge(vec![l(t, "Song", "A", ListenSource::LastFm)]);
        let r = s.merge(vec![
            l(t + 1_000, "Song", "A", ListenSource::Spotify),
            l(t + 60_000, "Song", "A", ListenSource::Spotify),
            l(t + 120_000, "Song", "A", ListenSource::Spotify),
        ]);
        assert_eq!((r.added, r.duplicates), (2, 1));
        // The nearest one was absorbed.
        assert!(s.iter().all(|x| x.ts != t + 1_000));
        // Re-importing the same Spotify file adds nothing.
        let r = s.merge(vec![
            l(t + 1_000, "Song", "A", ListenSource::Spotify),
            l(t + 60_000, "Song", "A", ListenSource::Spotify),
            l(t + 120_000, "Song", "A", ListenSource::Spotify),
        ]);
        assert_eq!(r.added, 0);
        assert_eq!(s.len(), 3);
    }

    #[test]
    fn cross_source_in_batch_absorbs_once() {
        let mut s = ListenStore::new();
        let t = utc(2024, 5, 1, 10);
        let r = s.merge(vec![
            l(t, "Song", "A", ListenSource::Spotify),
            l(t + 30_000, "Song", "A", ListenSource::LastFm),
            l(t + 60_000, "Song", "A", ListenSource::LastFm),
        ]);
        assert_eq!((r.added, r.duplicates), (2, 1));
    }
}
