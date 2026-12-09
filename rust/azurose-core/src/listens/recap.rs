//! Pure aggregation of a period of listens into a [`RecapSummary`].

use std::collections::{BTreeMap, HashMap, HashSet, VecDeque};

use super::store::ListenStore;
use super::time::{self, civil_from_days, days_from_civil, local_midnight_ms};
use super::{Listen, ListenSource, norm_key};
use crate::models::split_artists;

pub const MIN_MONTH_LISTENS: u32 = 10;
pub const MIN_YEAR_LISTENS: u32 = 30;

const DAY_MS: i64 = 86_400_000;
/// 2000-01-01T00:00:00Z: earliest start of a lifetime recap.
const LIFETIME_FLOOR_MS: i64 = 946_684_800_000;
/// Hard cap on zero-filled buckets in a summary.
const MAX_BUCKETS: usize = 4096;
const TOP_N: usize = 50;
const RECENT_N: usize = 50;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RecapPeriod {
    Month { year: i32, month: u32 },
    Year(i32),
    Last4Weeks,
    Last6Months,
    Lifetime,
}

impl RecapPeriod {
    /// `[from, to)` in epoch ms, on the local calendar.
    pub fn bounds(&self, now_ms: i64, store_first_ts: Option<i64>) -> (i64, i64) {
        match *self {
            Self::Month { year, month } => time::month_bounds(year, month),
            Self::Year(y) => time::year_bounds(y),
            Self::Last4Weeks => (now_ms.saturating_sub(28 * DAY_MS), now_ms),
            Self::Last6Months => {
                let n = time::to_local(now_ms);
                let total = n.year * 12 + n.month as i32 - 1 - 6;
                let (y, m) = (total.div_euclid(12), (total.rem_euclid(12) + 1) as u32);
                let d = n.day.min(time::days_in_month(y, m));
                (local_midnight_ms(y, m, d), now_ms)
            }
            // Floored at 2000-01-01 so a stray ancient listen cannot explode the bucket count.
            Self::Lifetime => (
                store_first_ts
                    .unwrap_or(now_ms)
                    .max(LIFETIME_FLOOR_MS)
                    .min(now_ms),
                now_ms,
            ),
        }
    }

    pub fn previous(&self) -> Option<RecapPeriod> {
        match *self {
            Self::Month { year, month: 1 } => Some(Self::Month {
                year: year - 1,
                month: 12,
            }),
            Self::Month { year, month } => Some(Self::Month {
                year,
                month: month - 1,
            }),
            Self::Year(y) => Some(Self::Year(y - 1)),
            _ => None,
        }
    }

    pub fn label(&self) -> String {
        match *self {
            Self::Month { year, month } => format!("{} {year}", time::month_name(month)),
            Self::Year(y) => y.to_string(),
            Self::Last4Weeks => "Last 4 weeks".into(),
            Self::Last6Months => "Last 6 months".into(),
            Self::Lifetime => "Lifetime".into(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct RankedTrack {
    pub title: String,
    pub artist: String,
    pub album: String,
    pub id: Option<String>,
    pub plays: u32,
    pub ms: u64,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct RankedArtist {
    pub name: String,
    pub plays: u32,
    pub ms: u64,
    /// Metadata of this artist's most-played track (picture lookup / cover fallback).
    pub sample_id: Option<String>,
    pub sample_title: String,
    pub sample_album: String,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct RankedAlbum {
    pub title: String,
    pub artist: String,
    pub id: Option<String>,
    pub plays: u32,
    pub ms: u64,
}

#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct Bucket {
    pub start_ms: i64,
    pub ms: u64,
    pub plays: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Persona {
    NightOwl,
    EarlyBird,
    Loyalist,
    Explorer,
    Marathoner,
    #[default]
    Eclectic,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct RecapSummary {
    pub period: Option<RecapPeriod>,
    pub from_ms: i64,
    pub to_ms: i64,
    pub listens: u32,
    pub total_ms: u64,
    pub distinct_tracks: u32,
    pub distinct_artists: u32,
    pub distinct_albums: u32,
    pub top_tracks: Vec<RankedTrack>,
    pub top_artists: Vec<RankedArtist>,
    pub top_albums: Vec<RankedAlbum>,
    /// Milliseconds per local hour of day.
    pub hours: [u64; 24],
    /// Milliseconds per weekday (0 = Monday).
    pub weekdays: [u64; 7],
    pub buckets: Vec<Bucket>,
    pub busiest_day: Option<Bucket>,
    pub active_days: u32,
    pub longest_streak_days: u32,
    pub new_artists: u32,
    pub first_listen: Option<RankedTrack>,
    /// Timestamp (epoch ms) of the first listen in the period.
    pub first_listen_ts: Option<i64>,
    pub monthly_top: Vec<(u32, RankedTrack)>,
    pub prev_total_ms: Option<u64>,
    pub persona: Persona,
    pub sources: Vec<(ListenSource, u32)>,
    pub recent: Vec<Listen>,
}

struct TrackAgg {
    t: RankedTrack,
}

struct ArtistAgg {
    a: RankedArtist,
    sample_plays: u32,
    sample_ms: u64,
}

fn artist_parts(raw: &str) -> Vec<&str> {
    let mut parts: Vec<&str> = split_artists(raw)
        .into_iter()
        .filter(|p| !p.trim().is_empty())
        .collect();
    if parts.is_empty() && !raw.trim().is_empty() {
        parts.push(raw.trim());
    }
    parts
}

fn first_part_key(raw: &str) -> String {
    match split_artists(raw).first() {
        Some(p) => norm_key(p),
        None => norm_key(raw),
    }
}

fn add_day(days: &mut BTreeMap<i64, (u64, u32)>, day: i64, ms: u64) {
    let e = days.entry(day).or_default();
    e.0 = e.0.saturating_add(ms);
    e.1 += 1;
}

fn sum_ms(store: &ListenStore, from: i64, to: i64) -> u64 {
    store.range(from, to).map(Listen::effective_ms).sum()
}

#[derive(Clone, Copy, PartialEq)]
enum Granularity {
    Day,
    Month,
    Year,
}

pub fn summarize(store: &ListenStore, period: RecapPeriod, now_ms: i64) -> RecapSummary {
    let (from, to) = period.bounds(now_ms, store.first_ts());
    let mut s = RecapSummary {
        period: Some(period),
        from_ms: from,
        to_ms: to,
        ..Default::default()
    };

    s.prev_total_ms = match period {
        RecapPeriod::Lifetime => None,
        RecapPeriod::Last4Weeks | RecapPeriod::Last6Months => Some(sum_ms(
            store,
            from.saturating_sub(to.saturating_sub(from)),
            from,
        )),
        _ => period.previous().map(|p| {
            let (pf, pt) = p.bounds(now_ms, store.first_ts());
            sum_ms(store, pf, pt)
        }),
    };

    let gran = match period {
        RecapPeriod::Month { .. } | RecapPeriod::Last4Weeks => Granularity::Day,
        RecapPeriod::Year(_) | RecapPeriod::Last6Months => Granularity::Month,
        RecapPeriod::Lifetime => Granularity::Year,
    };
    let is_year = matches!(period, RecapPeriod::Year(_));

    // Aggregation state.
    let mut tracks: Vec<TrackAgg> = Vec::new();
    let mut track_by_key: HashMap<String, usize> = HashMap::new();
    let mut track_by_raw: HashMap<(Option<&str>, &str, &str), usize> = HashMap::new();
    let mut artists: Vec<ArtistAgg> = Vec::new();
    let mut artist_by_key: HashMap<String, usize> = HashMap::new();
    let mut artist_by_raw: HashMap<&str, Vec<usize>> = HashMap::new();
    let mut albums: Vec<RankedAlbum> = Vec::new();
    let mut album_by_key: HashMap<String, usize> = HashMap::new();
    let mut album_by_raw: HashMap<(&str, &str), Option<usize>> = HashMap::new();
    let mut month_track: HashMap<(u32, usize), (u32, u64)> = HashMap::new();
    let mut src_counts: HashMap<ListenSource, u32> = HashMap::new();
    let mut recent: VecDeque<&Listen> = VecDeque::with_capacity(RECENT_N + 1);
    // local day number -> (ms, plays). Keyed, because the local day number can step back when
    // the clocks go back across midnight.
    let mut day_map: BTreeMap<i64, (u64, u32)> = BTreeMap::new();
    // Coarse buckets keyed by index since the first bucket.
    let mut coarse: HashMap<i64, (u64, u32)> = HashMap::new();

    for l in store.range(from, to) {
        let ms = l.effective_ms();
        s.listens += 1;
        s.total_ms += ms;
        *src_counts.entry(l.src).or_default() += 1;
        recent.push_back(l);
        if recent.len() > RECENT_N {
            recent.pop_front();
        }

        let lt = time::to_local(l.ts);
        s.hours[lt.hour as usize] += ms;
        s.weekdays[lt.weekday as usize] += ms;
        let dn = days_from_civil(lt.year, lt.month, lt.day);
        add_day(&mut day_map, dn, ms);
        match gran {
            Granularity::Day => {}
            Granularity::Month => {
                let e = coarse
                    .entry(lt.year as i64 * 12 + lt.month as i64 - 1)
                    .or_default();
                e.0 += ms;
                e.1 += 1;
            }
            Granularity::Year => {
                let e = coarse.entry(lt.year as i64).or_default();
                e.0 += ms;
                e.1 += 1;
            }
        }

        // Track.
        let raw_key = (l.id.as_deref(), l.artist.as_str(), l.title.as_str());
        let ti = match track_by_raw.get(&raw_key) {
            Some(&i) => i,
            None => {
                let key = match &l.id {
                    Some(id) => id.clone(),
                    None => format!("{}\u{1f}{}", norm_key(&l.artist), norm_key(&l.title)),
                };
                let i = *track_by_key.entry(key).or_insert_with(|| {
                    tracks.push(TrackAgg {
                        t: RankedTrack {
                            title: l.title.clone(),
                            artist: l.artist.clone(),
                            album: l.album.clone(),
                            id: l.id.clone(),
                            ..Default::default()
                        },
                    });
                    tracks.len() - 1
                });
                track_by_raw.insert(raw_key, i);
                i
            }
        };
        {
            let t = &mut tracks[ti].t;
            t.plays += 1;
            t.ms += ms;
            if t.id.is_none() {
                t.id = l.id.clone();
            }
        }
        if is_year {
            let e = month_track.entry((lt.month, ti)).or_default();
            e.0 += 1;
            e.1 += ms;
        }

        // Artists.
        let idxs = artist_by_raw.entry(l.artist.as_str()).or_insert_with(|| {
            artist_parts(&l.artist)
                .into_iter()
                .map(|name| {
                    *artist_by_key.entry(norm_key(name)).or_insert_with(|| {
                        artists.push(ArtistAgg {
                            a: RankedArtist {
                                name: name.to_string(),
                                ..Default::default()
                            },
                            sample_plays: 0,
                            sample_ms: 0,
                        });
                        artists.len() - 1
                    })
                })
                .collect()
        });
        for &ai in idxs.iter() {
            artists[ai].a.plays += 1;
            artists[ai].a.ms += ms;
        }

        // Albums.
        let al = *album_by_raw
            .entry((l.album.as_str(), l.artist.as_str()))
            .or_insert_with(|| {
                if l.album.trim().is_empty() {
                    return None;
                }
                let key = format!("{}\u{1f}{}", norm_key(&l.album), first_part_key(&l.artist));
                Some(*album_by_key.entry(key).or_insert_with(|| {
                    albums.push(RankedAlbum {
                        title: l.album.clone(),
                        artist: split_artists(&l.artist)
                            .first()
                            .map_or_else(|| l.artist.clone(), |p| p.to_string()),
                        ..Default::default()
                    });
                    albums.len() - 1
                }))
            });
        if let Some(ai) = al {
            let a = &mut albums[ai];
            a.plays += 1;
            a.ms += ms;
            if a.id.is_none() {
                a.id = l.id.clone();
            }
        }
    }

    s.distinct_tracks = tracks.len() as u32;
    s.distinct_artists = artists.len() as u32;
    s.distinct_albums = albums.len() as u32;

    // Sample track per artist: its most-played track in the period.
    for t in &tracks {
        if let Some(idxs) = artist_by_raw.get(t.t.artist.as_str()) {
            for &ai in idxs {
                let a = &mut artists[ai];
                if t.t.plays > a.sample_plays
                    || (t.t.plays == a.sample_plays && t.t.ms > a.sample_ms)
                {
                    a.sample_plays = t.t.plays;
                    a.sample_ms = t.t.ms;
                    a.a.sample_id = t.t.id.clone();
                    a.a.sample_title = t.t.title.clone();
                    a.a.sample_album = t.t.album.clone();
                }
            }
        }
    }

    // New artists: never heard before `from`.
    if !artists.is_empty() {
        let mut raws: HashSet<&str> = HashSet::new();
        for l in store.range(i64::MIN, from) {
            raws.insert(l.artist.as_str());
        }
        let mut before: HashSet<String> = HashSet::new();
        for raw in raws {
            for p in artist_parts(raw) {
                before.insert(norm_key(p));
            }
        }
        s.new_artists = artist_by_key
            .keys()
            .filter(|k| !before.contains(*k))
            .count() as u32;
    }

    // Day-level stats.
    let days: Vec<(i64, u64, u32)> = day_map.into_iter().map(|(d, (ms, p))| (d, ms, p)).collect();
    s.active_days = days.len() as u32;
    let mut run = 0u32;
    let mut prev_day = i64::MIN;
    for &(d, _, _) in &days {
        run = if prev_day != i64::MIN && d == prev_day + 1 {
            run + 1
        } else {
            1
        };
        s.longest_streak_days = s.longest_streak_days.max(run);
        prev_day = d;
    }
    let day_bucket = |(d, ms, plays): (i64, u64, u32)| {
        let (y, m, dd) = civil_from_days(d);
        Bucket {
            start_ms: local_midnight_ms(y, m, dd),
            ms,
            plays,
        }
    };
    for &d in &days {
        if s.busiest_day.is_none_or(|b| d.1 > b.ms) {
            s.busiest_day = Some(day_bucket(d));
        }
    }

    // Contiguous, zero-filled buckets.
    if to > from && s.listens > 0 || (to > from && gran != Granularity::Year) {
        let last_ts = to - 1;
        let (a, b) = (time::to_local(from), time::to_local(last_ts));
        match gran {
            Granularity::Day => {
                let (d0, d1) = (
                    time::local_day_number(from),
                    time::local_day_number(last_ts),
                );
                let by_day: HashMap<i64, (u64, u32)> =
                    days.iter().map(|&(d, ms, p)| (d, (ms, p))).collect();
                for d in (d0..=d1).take(MAX_BUCKETS) {
                    let (ms, plays) = by_day.get(&d).copied().unwrap_or_default();
                    s.buckets.push(day_bucket((d, ms, plays)));
                }
            }
            Granularity::Month => {
                let (m0, m1) = (
                    a.year * 12 + a.month as i32 - 1,
                    b.year * 12 + b.month as i32 - 1,
                );
                for m in (m0..=m1).take(MAX_BUCKETS) {
                    let (ms, plays) = coarse.get(&(m as i64)).copied().unwrap_or_default();
                    s.buckets.push(Bucket {
                        start_ms: local_midnight_ms(
                            m.div_euclid(12),
                            (m.rem_euclid(12) + 1) as u32,
                            1,
                        ),
                        ms,
                        plays,
                    });
                }
            }
            Granularity::Year => {
                for y in (a.year..=b.year).take(MAX_BUCKETS) {
                    let (ms, plays) = coarse.get(&(y as i64)).copied().unwrap_or_default();
                    s.buckets.push(Bucket {
                        start_ms: local_midnight_ms(y, 1, 1),
                        ms,
                        plays,
                    });
                }
            }
        }
    }

    // Rankings.
    let mut ranked_tracks: Vec<RankedTrack> = tracks.iter().map(|t| t.t.clone()).collect();
    let cmp_track = |a: &RankedTrack, b: &RankedTrack| {
        b.plays
            .cmp(&a.plays)
            .then(b.ms.cmp(&a.ms))
            .then_with(|| a.title.cmp(&b.title))
            .then_with(|| a.artist.cmp(&b.artist))
    };
    ranked_tracks.sort_by(cmp_track);
    ranked_tracks.truncate(TOP_N);
    s.top_tracks = ranked_tracks;

    let top_artist_ms = artists.iter().map(|a| a.a.ms).max().unwrap_or(0);
    let mut ranked_artists: Vec<RankedArtist> = artists.into_iter().map(|a| a.a).collect();
    ranked_artists.sort_by(|a, b| {
        b.plays
            .cmp(&a.plays)
            .then(b.ms.cmp(&a.ms))
            .then_with(|| a.name.cmp(&b.name))
    });
    ranked_artists.truncate(TOP_N);
    s.top_artists = ranked_artists;

    albums.sort_by(|a, b| {
        b.plays
            .cmp(&a.plays)
            .then(b.ms.cmp(&a.ms))
            .then_with(|| a.title.cmp(&b.title))
            .then_with(|| a.artist.cmp(&b.artist))
    });
    albums.truncate(TOP_N);
    s.top_albums = albums;

    if let Some(first) = store.range(from, to).next() {
        s.first_listen_ts = Some(first.ts);
        s.first_listen = Some(RankedTrack {
            title: first.title.clone(),
            artist: first.artist.clone(),
            album: first.album.clone(),
            id: first.id.clone(),
            plays: 1,
            ms: first.effective_ms(),
        });
    }

    if is_year {
        let mut best: HashMap<u32, (usize, u32, u64)> = HashMap::new();
        for (&(m, ti), &(plays, ms)) in &month_track {
            let better = match best.get(&m) {
                None => true,
                Some(&(bi, bp, bm)) => {
                    plays > bp
                        || (plays == bp && ms > bm)
                        || (plays == bp && ms == bm && tracks[ti].t.title < tracks[bi].t.title)
                }
            };
            if better {
                best.insert(m, (ti, plays, ms));
            }
        }
        let mut v: Vec<(u32, RankedTrack)> = best
            .into_iter()
            .map(|(m, (ti, plays, ms))| {
                let mut t = tracks[ti].t.clone();
                t.plays = plays;
                t.ms = ms;
                (m, t)
            })
            .collect();
        v.sort_by_key(|(m, _)| *m);
        s.monthly_top = v;
    }

    let mut sources: Vec<(ListenSource, u32)> = src_counts.into_iter().collect();
    sources.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.label().cmp(b.0.label())));
    s.sources = sources;
    s.recent = recent.into_iter().rev().cloned().collect();

    s.persona = persona(&s, top_artist_ms);
    s
}

fn persona(s: &RecapSummary, top_artist_ms: u64) -> Persona {
    if s.total_ms == 0 {
        return Persona::Eclectic;
    }
    let total = s.total_ms as f64;
    let night: u64 = [22usize, 23, 0, 1, 2, 3].iter().map(|&h| s.hours[h]).sum();
    let early: u64 = s.hours[5..=8].iter().sum();
    if night as f64 >= 0.35 * total {
        Persona::NightOwl
    } else if early as f64 >= 0.30 * total {
        Persona::EarlyBird
    } else if top_artist_ms as f64 >= 0.25 * total {
        Persona::Loyalist
    } else if s.distinct_artists >= 20 && s.new_artists * 10 >= s.distinct_artists * 3 {
        Persona::Explorer
    } else if s.longest_streak_days >= 14
        || s.total_ms / u64::from(s.active_days.max(1)) >= 2 * 3_600_000
    {
        Persona::Marathoner
    } else {
        Persona::Eclectic
    }
}

/// Which recap, if any, should be offered now. The year wins over the month.
pub fn recap_due(
    store: &ListenStore,
    now_ms: i64,
    seen_month: &str,
    seen_year: i32,
) -> Option<RecapPeriod> {
    let n = time::to_local(now_ms);
    let prev_year = n.year - 1;
    if seen_year < prev_year {
        let (a, b) = time::year_bounds(prev_year);
        if store.range(a, b).count() as u32 >= MIN_YEAR_LISTENS {
            return Some(RecapPeriod::Year(prev_year));
        }
    }
    let (y, m) = if n.month == 1 {
        (n.year - 1, 12)
    } else {
        (n.year, n.month - 1)
    };
    if seen_month < time::month_key(y, m).as_str() {
        let (a, b) = time::month_bounds(y, m);
        if store.range(a, b).count() as u32 >= MIN_MONTH_LISTENS {
            return Some(RecapPeriod::Month { year: y, month: m });
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    const H: i64 = 3_600_000;

    fn at(y: i32, m: u32, d: u32, h: i64) -> i64 {
        local_midnight_ms(y, m, d) + h * H + H / 2
    }

    fn lis(ts: i64, title: &str, artist: &str, album: &str, ms: u32) -> Listen {
        Listen {
            ts,
            ms,
            title: title.into(),
            artist: artist.into(),
            album: album.into(),
            ..Default::default()
        }
    }

    fn store_of(v: Vec<Listen>) -> ListenStore {
        let mut s = ListenStore::new();
        s.merge(v);
        s
    }

    fn now() -> i64 {
        at(2026, 12, 6, 12)
    }

    #[test]
    fn day_aggregation_merges_non_monotonic_day_numbers() {
        // Clocks going back across midnight: the local day number steps 10, 11, 10.
        let mut m = BTreeMap::new();
        add_day(&mut m, 10, 100);
        add_day(&mut m, 11, 200);
        add_day(&mut m, 10, 300);
        let v: Vec<_> = m.into_iter().collect();
        assert_eq!(v, vec![(10, (400, 2)), (11, (200, 1))]);
    }

    #[test]
    fn totals_ordering_and_artist_split() {
        let v = vec![
            lis(at(2026, 11, 2, 12), "Song1", "A & B", "Alb", 100_000),
            lis(at(2026, 11, 3, 12), "Song1", "A & B", "Alb", 100_000),
            lis(at(2026, 11, 4, 12), "Song2", "A", "Alb", 50_000),
            lis(at(2026, 10, 4, 12), "Old", "C", "", 70_000),
        ];
        let s = summarize(
            &store_of(v),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.listens, 3);
        assert_eq!(s.total_ms, 250_000);
        assert_eq!(s.distinct_tracks, 2);
        assert_eq!(s.distinct_artists, 2);
        assert_eq!(s.distinct_albums, 1);
        assert_eq!(s.top_tracks[0].title, "Song1");
        assert_eq!(s.top_tracks[0].plays, 2);
        assert_eq!(s.top_artists[0].name, "A");
        assert_eq!(s.top_artists[0].plays, 3);
        assert_eq!(s.top_artists[0].sample_title, "Song1");
        assert_eq!(s.top_artists[1].name, "B");
        assert_eq!(s.top_artists[1].plays, 2);
        assert_eq!(s.top_albums[0].plays, 3);
        assert_eq!(s.prev_total_ms, Some(70_000));
        assert_eq!(s.first_listen.as_ref().unwrap().title, "Song1");
        assert_eq!(s.first_listen_ts, Some(at(2026, 11, 2, 12)));
        assert_eq!(s.recent[0].title, "Song2");
        assert_eq!(s.sources, vec![(ListenSource::Local, 3)]);
    }

    #[test]
    fn daily_buckets_are_contiguous_and_streak_counted() {
        let v = vec![
            lis(at(2026, 11, 1, 12), "a", "A", "", 1000),
            lis(at(2026, 11, 2, 12), "b", "A", "", 1000),
            lis(at(2026, 11, 3, 12), "c", "A", "", 5000),
            lis(at(2026, 11, 3, 13), "c", "A", "", 5000),
            lis(at(2026, 11, 10, 12), "d", "A", "", 1000),
        ];
        let s = summarize(
            &store_of(v),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.buckets.len(), 30);
        for w in s.buckets.windows(2) {
            assert!(w[1].start_ms > w[0].start_ms);
        }
        assert_eq!(s.buckets.iter().map(|b| b.plays).sum::<u32>(), 5);
        assert_eq!(s.buckets[2].plays, 2);
        assert_eq!(s.buckets[5].plays, 0);
        assert_eq!(s.active_days, 4);
        assert_eq!(s.longest_streak_days, 3);
        assert_eq!(s.busiest_day.unwrap().ms, 10_000);
        assert_eq!(s.hours.iter().sum::<u64>(), s.total_ms);
        assert_eq!(s.weekdays.iter().sum::<u64>(), s.total_ms);
    }

    #[test]
    fn year_has_monthly_buckets_and_monthly_top() {
        let v = vec![
            lis(at(2026, 1, 5, 12), "a", "A", "", 1000),
            lis(at(2026, 3, 5, 12), "b", "A", "", 1000),
            lis(at(2026, 3, 6, 12), "b", "A", "", 1000),
        ];
        let s = summarize(&store_of(v), RecapPeriod::Year(2026), now());
        assert_eq!(s.buckets.len(), 12);
        assert_eq!(s.buckets[1].plays, 0);
        assert_eq!(s.buckets[2].plays, 2);
        assert_eq!(s.monthly_top.len(), 2);
        assert_eq!(s.monthly_top[1].0, 3);
        assert_eq!(s.monthly_top[1].1.plays, 2);
        assert!(s.prev_total_ms == Some(0));
    }

    #[test]
    fn new_artists_counts_only_unheard() {
        let v = vec![
            lis(at(2026, 10, 5, 12), "x", "Old", "", 1000),
            lis(at(2026, 11, 5, 12), "x", "Old", "", 1000),
            lis(at(2026, 11, 6, 12), "y", "Fresh", "", 1000),
        ];
        let s = summarize(
            &store_of(v),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.distinct_artists, 2);
        assert_eq!(s.new_artists, 1);
    }

    #[test]
    fn last_periods_and_lifetime() {
        let v = vec![
            lis(at(2025, 1, 5, 12), "x", "A", "", 1000),
            lis(at(2026, 12, 1, 12), "y", "A", "", 1000),
        ];
        let st = store_of(v);
        let s = summarize(&st, RecapPeriod::Last4Weeks, now());
        assert_eq!(s.listens, 1);
        assert_eq!(s.buckets.len(), 29);
        let s = summarize(&st, RecapPeriod::Last6Months, now());
        assert_eq!(s.listens, 1);
        assert_eq!(s.buckets.len(), 7);
        let s = summarize(&st, RecapPeriod::Lifetime, now());
        assert_eq!(s.listens, 2);
        assert_eq!(s.buckets.len(), 2);
        assert_eq!(s.prev_total_ms, None);
        assert_eq!(
            RecapPeriod::Month {
                year: 2026,
                month: 1
            }
            .previous(),
            Some(RecapPeriod::Month {
                year: 2025,
                month: 12
            })
        );
        assert_eq!(
            RecapPeriod::Month {
                year: 2026,
                month: 11
            }
            .label(),
            "November 2026"
        );
        let empty = summarize(&ListenStore::new(), RecapPeriod::Lifetime, now());
        assert!(empty.buckets.is_empty());
    }

    #[test]
    fn recap_due_precedence_and_thresholds() {
        let mut v = Vec::new();
        for i in 0..12 {
            v.push(lis(
                at(2026, 11, 1 + i, 12),
                &format!("t{i}"),
                "A",
                "",
                1000,
            ));
        }
        let st = store_of(v);
        // Early December: November is due.
        assert_eq!(
            recap_due(&st, now(), "", 2025),
            Some(RecapPeriod::Month {
                year: 2026,
                month: 11
            })
        );
        assert_eq!(recap_due(&st, now(), "2026-11", 2025), None);
        assert_eq!(recap_due(&st, now(), "2026-12", 2025), None);

        // January: the year wins when enough listens, else the month.
        let mut v = Vec::new();
        for i in 0..40 {
            v.push(lis(
                at(2026, 12, 1 + (i % 28), 12) + i as i64 * 1000,
                &format!("t{i}"),
                "A",
                "",
                1000,
            ));
        }
        let st = store_of(v);
        let jan = at(2027, 1, 3, 12);
        assert_eq!(recap_due(&st, jan, "", 2025), Some(RecapPeriod::Year(2026)));
        assert_eq!(
            recap_due(&st, jan, "", 2026),
            Some(RecapPeriod::Month {
                year: 2026,
                month: 12
            })
        );
        assert_eq!(recap_due(&ListenStore::new(), jan, "", 0), None);
    }

    #[test]
    fn personas() {
        let night: Vec<Listen> = (0..10)
            .map(|i| {
                lis(
                    at(2026, 11, 1 + i, 0),
                    &format!("t{i}"),
                    &format!("A{i}"),
                    "",
                    1000,
                )
            })
            .collect();
        let s = summarize(
            &store_of(night),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.persona, Persona::NightOwl);

        let early: Vec<Listen> = (0..10)
            .map(|i| {
                lis(
                    at(2026, 11, 1 + i, 6),
                    &format!("t{i}"),
                    &format!("A{i}"),
                    "",
                    1000,
                )
            })
            .collect();
        let s = summarize(
            &store_of(early),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.persona, Persona::EarlyBird);

        let loyal: Vec<Listen> = (0..10)
            .map(|i| lis(at(2026, 11, 1 + i, 14), &format!("t{i}"), "Same", "", 1000))
            .collect();
        let s = summarize(
            &store_of(loyal),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.persona, Persona::Loyalist);

        // 25 distinct artists, all new, spread over the day.
        let explorer: Vec<Listen> = (0..25)
            .map(|i| {
                lis(
                    at(2026, 11, 1 + (i % 25), 14),
                    &format!("t{i}"),
                    &format!("A{i}"),
                    "",
                    1000,
                )
            })
            .collect();
        let s = summarize(
            &store_of(explorer),
            RecapPeriod::Month {
                year: 2026,
                month: 11,
            },
            now(),
        );
        assert_eq!(s.persona, Persona::Explorer);

        let s = summarize(&ListenStore::new(), RecapPeriod::Year(2026), now());
        assert_eq!(s.persona, Persona::Eclectic);
    }

    #[test]
    fn lifetime_start_is_floored_at_2000() {
        let (from, to) = RecapPeriod::Lifetime.bounds(now(), Some(0));
        assert_eq!(from, LIFETIME_FLOOR_MS);
        assert_eq!(to, now());
        let mut st = ListenStore::new();
        st.merge(vec![Listen {
            ts: 1000,
            title: "T".into(),
            artist: "A".into(),
            ..Default::default()
        }]);
        let s = summarize(&st, RecapPeriod::Lifetime, now());
        assert!(s.buckets.len() < 100);
    }
}
