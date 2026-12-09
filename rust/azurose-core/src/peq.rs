//! Parametric equalizer (PEQ): RBJ biquad coefficients, frequency-response curve, headroom
//! auto-preamp calculation, and Equalizer APO / AutoEQ `.txt` import & export.

use std::collections::HashSet;
use std::f64::consts::PI;

use serde::{Deserialize, Serialize};

pub const MAX_PEQ_BANDS: usize = 32;
pub const MAX_PEQ_PROFILES: usize = 64;
pub const PEQ_MIN_FREQ_HZ: f64 = 20.0;
pub const PEQ_MAX_FREQ_HZ: f64 = 20_000.0;
pub const PEQ_MIN_GAIN_DB: f64 = -24.0;
pub const PEQ_MAX_GAIN_DB: f64 = 24.0;
pub const PEQ_MIN_Q: f64 = 0.1;
pub const PEQ_MAX_Q: f64 = 20.0;
pub const PEQ_DEFAULT_Q: f64 = 0.707;
pub const PEQ_MIN_PREAMP_DB: f64 = -24.0;
pub const PEQ_MAX_PREAMP_DB: f64 = 12.0;
pub const MAX_APO_TEXT_BYTES: usize = 256 * 1024;

const CURVE_REF_SAMPLE_RATE_HZ: f64 = 48_000.0;
const AUTO_PREAMP_SAMPLE_POINTS: usize = 128;

/// Supported parametric filter shapes (matches Equalizer APO / AutoEQ conventions).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase")]
pub enum PeqFilterType {
    /// Peaking / bell filter (`PK`, `PEAK`, `PEAKING`).
    #[default]
    Pk,
    /// Low-shelf filter (`LS`, `LSC`, `LSQ`, `LOWSHELF`).
    Ls,
    /// High-shelf filter (`HS`, `HSC`, `HSQ`, `HIGHSHELF`).
    Hs,
    /// Low-pass filter (`LP`, `LPQ`, `LOWPASS`).
    Lp,
    /// High-pass filter (`HP`, `HPQ`, `HIGHPASS`).
    Hp,
}

impl PeqFilterType {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Pk => "PK",
            Self::Ls => "LS",
            Self::Hs => "HS",
            Self::Lp => "LP",
            Self::Hp => "HP",
        }
    }

    pub fn parse(raw: &str) -> Option<Self> {
        match raw.trim().to_ascii_uppercase().as_str() {
            "PK" | "PEAK" | "PEAKING" => Some(Self::Pk),
            "LS" | "LSC" | "LSQ" | "LOWSHELF" | "LOW_SHELF" => Some(Self::Ls),
            "HS" | "HSC" | "HSQ" | "HIGHSHELF" | "HIGH_SHELF" => Some(Self::Hs),
            "LP" | "LPQ" | "LOWPASS" | "LOW_PASS" => Some(Self::Lp),
            "HP" | "HPQ" | "HIGHPASS" | "HIGH_PASS" => Some(Self::Hp),
            _ => None,
        }
    }

    pub const fn uses_gain(self) -> bool {
        matches!(self, Self::Pk | Self::Ls | Self::Hs)
    }

    pub const fn default_q(self) -> f64 {
        match self {
            Self::Pk => 1.0,
            Self::Ls | Self::Hs | Self::Lp | Self::Hp => PEQ_DEFAULT_Q,
        }
    }
}

/// One parametric EQ filter band.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "PascalCase", default)]
pub struct PeqBand {
    pub enabled: bool,
    pub filter_type: PeqFilterType,
    pub freq_hz: f64,
    pub gain_db: f64,
    pub q: f64,
}

impl Default for PeqBand {
    fn default() -> Self {
        Self {
            enabled: true,
            filter_type: PeqFilterType::Pk,
            freq_hz: 1000.0,
            gain_db: 0.0,
            q: 1.0,
        }
    }
}

impl PeqBand {
    /// Clamps every parameter to safe, finite bounds; non-gain filters (`LP`/`HP`) zero `gain_db`.
    pub fn sanitized(self) -> Self {
        let freq_hz = if self.freq_hz.is_finite() {
            self.freq_hz.clamp(PEQ_MIN_FREQ_HZ, PEQ_MAX_FREQ_HZ)
        } else {
            1000.0
        };
        let gain_db = if !self.filter_type.uses_gain() {
            0.0
        } else if self.gain_db.is_finite() {
            self.gain_db.clamp(PEQ_MIN_GAIN_DB, PEQ_MAX_GAIN_DB)
        } else {
            0.0
        };
        let q = if self.q.is_finite() {
            self.q.clamp(PEQ_MIN_Q, PEQ_MAX_Q)
        } else {
            self.filter_type.default_q()
        };
        Self {
            enabled: self.enabled,
            filter_type: self.filter_type,
            freq_hz,
            gain_db,
            q,
        }
    }
}

/// A saved parametric EQ preset/profile (e.g. imported from AutoEQ or created by the user).
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, Default)]
#[serde(rename_all = "PascalCase", default)]
pub struct PeqProfile {
    pub name: String,
    pub preamp_db: f64,
    pub bands: Vec<PeqBand>,
}

impl PeqProfile {
    pub fn sanitized(self) -> Option<Self> {
        let name = self.name.trim();
        if name.is_empty() {
            return None;
        }
        Some(Self {
            name: name.to_owned(),
            preamp_db: sanitize_peq_preamp_db(self.preamp_db),
            bands: sanitize_peq_bands(self.bands),
        })
    }
}

/// Normalized (`a0 = 1.0`) second-order IIR biquad coefficients.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BiquadCoeffs {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

/// Result of parsing an Equalizer APO / AutoEQ text configuration.
#[derive(Debug, Clone, PartialEq)]
pub struct ApoImportResult {
    pub preamp_db: Option<f64>,
    pub bands: Vec<PeqBand>,
    pub skipped_lines: usize,
}

pub fn sanitize_peq_preamp_db(db: f64) -> f64 {
    if db.is_finite() {
        db.clamp(PEQ_MIN_PREAMP_DB, PEQ_MAX_PREAMP_DB)
    } else {
        0.0
    }
}

pub fn sanitize_peq_bands(bands: impl IntoIterator<Item = PeqBand>) -> Vec<PeqBand> {
    bands
        .into_iter()
        .take(MAX_PEQ_BANDS)
        .map(PeqBand::sanitized)
        .collect()
}

/// Sanitizes profiles, deduplicating case-insensitively (last occurrence wins) and capping count.
pub fn sanitize_peq_profiles(profiles: impl IntoIterator<Item = PeqProfile>) -> Vec<PeqProfile> {
    let mut cleaned: Vec<PeqProfile> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    let valid: Vec<PeqProfile> = profiles.into_iter().filter_map(PeqProfile::sanitized).collect();
    for profile in valid.into_iter().rev() {
        let key = profile.name.to_ascii_lowercase();
        if seen.insert(key) {
            cleaned.push(profile);
            if cleaned.len() >= MAX_PEQ_PROFILES {
                break;
            }
        }
    }
    cleaned.reverse();
    cleaned
}

/// Computes normalized RBJ Audio EQ Cookbook biquad coefficients for `band` at `sample_rate`.
/// Returns `None` when the band is disabled, flat (within 1e-4 dB), or too close to Nyquist.
pub fn biquad_coeffs(band: &PeqBand, sample_rate: f64) -> Option<BiquadCoeffs> {
    if !band.enabled || !sample_rate.is_finite() || sample_rate <= 0.0 {
        return None;
    }
    let b = band.clone().sanitized();
    if b.freq_hz >= sample_rate * 0.495 {
        return None;
    }
    if b.filter_type.uses_gain() && b.gain_db.abs() < 1e-4 {
        return None;
    }

    let w0 = 2.0 * PI * b.freq_hz / sample_rate;
    let cos_w0 = w0.cos();
    let sin_w0 = w0.sin();
    let alpha = sin_w0 / (2.0 * b.q);

    let (b0, b1, b2, a0, a1, a2) = match b.filter_type {
        PeqFilterType::Pk => {
            let a = 10.0_f64.powf(b.gain_db / 40.0);
            (
                1.0 + alpha * a,
                -2.0 * cos_w0,
                1.0 - alpha * a,
                1.0 + alpha / a,
                -2.0 * cos_w0,
                1.0 - alpha / a,
            )
        }
        PeqFilterType::Ls => {
            let a = 10.0_f64.powf(b.gain_db / 40.0);
            let beta = 2.0 * a.sqrt() * alpha;
            (
                a * ((a + 1.0) - (a - 1.0) * cos_w0 + beta),
                2.0 * a * ((a - 1.0) - (a + 1.0) * cos_w0),
                a * ((a + 1.0) - (a - 1.0) * cos_w0 - beta),
                (a + 1.0) + (a - 1.0) * cos_w0 + beta,
                -2.0 * ((a - 1.0) + (a + 1.0) * cos_w0),
                (a + 1.0) + (a - 1.0) * cos_w0 - beta,
            )
        }
        PeqFilterType::Hs => {
            let a = 10.0_f64.powf(b.gain_db / 40.0);
            let beta = 2.0 * a.sqrt() * alpha;
            (
                a * ((a + 1.0) + (a - 1.0) * cos_w0 + beta),
                -2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0),
                a * ((a + 1.0) + (a - 1.0) * cos_w0 - beta),
                (a + 1.0) - (a - 1.0) * cos_w0 + beta,
                2.0 * ((a - 1.0) - (a + 1.0) * cos_w0),
                (a + 1.0) - (a - 1.0) * cos_w0 - beta,
            )
        }
        PeqFilterType::Lp => {
            let half = (1.0 - cos_w0) * 0.5;
            (
                half,
                1.0 - cos_w0,
                half,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            )
        }
        PeqFilterType::Hp => {
            let half = (1.0 + cos_w0) * 0.5;
            (
                half,
                -(1.0 + cos_w0),
                half,
                1.0 + alpha,
                -2.0 * cos_w0,
                1.0 - alpha,
            )
        }
    };

    if !a0.is_finite() || a0.abs() < 1e-18 {
        return None;
    }
    let inv_a0 = 1.0 / a0;
    Some(BiquadCoeffs {
        b0: b0 * inv_a0,
        b1: b1 * inv_a0,
        b2: b2 * inv_a0,
        a1: a1 * inv_a0,
        a2: a2 * inv_a0,
    })
}

/// Exact closed-form biquad magnitude response in dB at `freq_hz` (`sample_rate` Hz).
pub fn biquad_mag_db(c: &BiquadCoeffs, freq_hz: f64, sample_rate: f64) -> f64 {
    let phi = (PI * freq_hz / sample_rate).sin().powi(2);
    let num = ((c.b0 + c.b1 + c.b2).powi(2)
        - 4.0 * (c.b0 * c.b1 + 4.0 * c.b0 * c.b2 + c.b1 * c.b2) * phi
        + 16.0 * c.b0 * c.b2 * phi * phi)
        .max(1e-24);
    let den = ((1.0 + c.a1 + c.a2).powi(2)
        - 4.0 * (c.a1 + 4.0 * c.a2 + c.a1 * c.a2) * phi
        + 16.0 * c.a2 * phi * phi)
        .max(1e-24);
    10.0 * (num / den).log10()
}

fn active_reference_coeffs(bands: &[PeqBand]) -> Vec<BiquadCoeffs> {
    bands
        .iter()
        .take(MAX_PEQ_BANDS)
        .filter_map(|b| biquad_coeffs(b, CURVE_REF_SAMPLE_RATE_HZ))
        .collect()
}

fn sum_mag_db(coeffs: &[BiquadCoeffs], freq_hz: f64) -> f64 {
    coeffs
        .iter()
        .map(|c| biquad_mag_db(c, freq_hz, CURVE_REF_SAMPLE_RATE_HZ))
        .sum()
}

/// Computes the effective preamp in dB. When `auto_preamp` is true, inspects the combined filter
/// response across `20..20000 Hz` (plus each enabled band's center frequency) and offsets the peak
/// positive boost so overlapping peaks never clip.
pub fn effective_preamp_db(preamp_db: f64, auto_preamp: bool, bands: &[PeqBand]) -> f64 {
    if !auto_preamp {
        return sanitize_peq_preamp_db(preamp_db);
    }
    let coeffs = active_reference_coeffs(bands);
    if coeffs.is_empty() {
        return 0.0;
    }

    let mut max_boost = 0.0_f64;
    let ratio = PEQ_MAX_FREQ_HZ / PEQ_MIN_FREQ_HZ;
    for i in 0..AUTO_PREAMP_SAMPLE_POINTS {
        let t = i as f64 / (AUTO_PREAMP_SAMPLE_POINTS - 1) as f64;
        let f = PEQ_MIN_FREQ_HZ * ratio.powf(t);
        max_boost = max_boost.max(sum_mag_db(&coeffs, f));
    }
    for band in bands.iter().take(MAX_PEQ_BANDS).filter(|b| b.enabled) {
        let f = band.clone().sanitized().freq_hz;
        max_boost = max_boost.max(sum_mag_db(&coeffs, f));
    }

    let raw = (-max_boost).clamp(PEQ_MIN_PREAMP_DB, 0.0);
    let rounded = (raw * 10.0).round() / 10.0;
    if rounded == 0.0 { 0.0 } else { rounded }
}

/// Evaluates the combined PEQ magnitude response in dB (including effective preamp) at `points`
/// logarithmically spaced frequencies from `20 Hz` to `20 kHz`.
pub fn response_curve_db(
    preamp_db: f64,
    auto_preamp: bool,
    bands: &[PeqBand],
    points: usize,
) -> Vec<f64> {
    let n = points.clamp(2, 256);
    let preamp = effective_preamp_db(preamp_db, auto_preamp, bands);
    let coeffs = active_reference_coeffs(bands);
    if coeffs.is_empty() {
        return vec![preamp; n];
    }
    let ratio = PEQ_MAX_FREQ_HZ / PEQ_MIN_FREQ_HZ;
    (0..n)
        .map(|i| {
            let t = i as f64 / (n - 1) as f64;
            let f = PEQ_MIN_FREQ_HZ * ratio.powf(t);
            preamp + sum_mag_db(&coeffs, f)
        })
        .collect()
}

/// Parses Equalizer APO / AutoEQ `.txt` lines (`Preamp:` and `Filter [N]: ON|OFF ...`).
pub fn parse_apo(text: &str) -> Result<ApoImportResult, String> {
    if text.len() > MAX_APO_TEXT_BYTES {
        return Err("APO configuration exceeds 256 KB limit".to_owned());
    }

    let mut preamp_db: Option<f64> = None;
    let mut bands: Vec<PeqBand> = Vec::new();
    let mut skipped_lines = 0_usize;

    for raw_line in text.lines() {
        let stripped = strip_line_comment(raw_line).trim();
        if stripped.is_empty() {
            continue;
        }
        let lower = stripped.to_ascii_lowercase();
        if lower.starts_with("preamp:") {
            if let Some(val) = parse_preamp_line(&stripped[7..]) {
                preamp_db = Some(sanitize_peq_preamp_db(val));
            } else {
                skipped_lines += 1;
            }
            continue;
        }
        if lower.starts_with("filter")
            && let Some(colon) = stripped.find(':')
        {
            let head = stripped[..colon].trim();
            if is_filter_header(head) {
                match parse_filter_body(&stripped[colon + 1..]) {
                    FilterLine::Band(b) => {
                        if bands.len() < MAX_PEQ_BANDS {
                            bands.push(b);
                        } else {
                            skipped_lines += 1;
                        }
                    }
                    FilterLine::None => {}
                    FilterLine::Invalid => skipped_lines += 1,
                }
                continue;
            }
        }
        skipped_lines += 1;
    }

    if preamp_db.is_none() && bands.is_empty() {
        return Err("No valid Preamp or Filter lines found".to_owned());
    }

    Ok(ApoImportResult {
        preamp_db,
        bands,
        skipped_lines,
    })
}

/// Formats a PEQ configuration as Equalizer APO / AutoEQ `.txt` text.
pub fn format_apo(preamp_db: f64, bands: &[PeqBand]) -> String {
    let mut out = String::new();
    let p = sanitize_peq_preamp_db(preamp_db);
    out.push_str(&format!("Preamp: {p:.1} dB\n"));
    for (idx, raw) in bands.iter().take(MAX_PEQ_BANDS).enumerate() {
        let b = raw.clone().sanitized();
        let state = if b.enabled { "ON" } else { "OFF" };
        let kind = b.filter_type.as_str();
        let freq = format_clean_float(b.freq_hz, 2);
        let q = format_clean_float(b.q, 3);
        if b.filter_type.uses_gain() {
            out.push_str(&format!(
                "Filter {}: {state} {kind} Fc {freq} Hz Gain {:.1} dB Q {q}\n",
                idx + 1,
                b.gain_db
            ));
        } else {
            out.push_str(&format!(
                "Filter {}: {state} {kind} Fc {freq} Hz Q {q}\n",
                idx + 1
            ));
        }
    }
    out
}

fn format_clean_float(value: f64, max_decimals: usize) -> String {
    let formatted = format!("{value:.max_decimals$}");
    if formatted.contains('.') {
        formatted
            .trim_end_matches('0')
            .trim_end_matches('.')
            .to_owned()
    } else {
        formatted
    }
}

fn strip_line_comment(line: &str) -> &str {
    let line = line.trim_start_matches('\u{feff}');
    let mut end = line.len();
    for marker in ["#", ";", "//"] {
        if let Some(pos) = line.find(marker) {
            end = end.min(pos);
        }
    }
    &line[..end]
}

fn is_filter_header(head: &str) -> bool {
    let mut parts = head.split_whitespace();
    let Some(first) = parts.next() else {
        return false;
    };
    if !first.eq_ignore_ascii_case("filter") {
        return false;
    }
    match parts.next() {
        None => true,
        Some(num) => parts.next().is_none() && num.chars().all(|c| c.is_ascii_digit()),
    }
}

fn parse_preamp_line(body: &str) -> Option<f64> {
    let tok = body.split_whitespace().next()?;
    let (val, unit) = split_number_and_unit(tok)?;
    if unit.is_empty() || unit.eq_ignore_ascii_case("db") {
        Some(val)
    } else {
        None
    }
}

enum FilterLine {
    Band(PeqBand),
    None,
    Invalid,
}

fn parse_filter_body(body: &str) -> FilterLine {
    let tokens: Vec<&str> = body.split_whitespace().collect();
    if tokens.is_empty() {
        return FilterLine::Invalid;
    }

    let mut i = 0;
    let enabled = if tokens[i].eq_ignore_ascii_case("on") {
        i += 1;
        true
    } else if tokens[i].eq_ignore_ascii_case("off") {
        i += 1;
        false
    } else {
        true
    };

    if i >= tokens.len() {
        return FilterLine::Invalid;
    }
    if tokens[i].eq_ignore_ascii_case("none") {
        return FilterLine::None;
    }
    let Some(filter_type) = PeqFilterType::parse(tokens[i]) else {
        return FilterLine::Invalid;
    };
    i += 1;

    let mut freq_hz: Option<f64> = None;
    let mut gain_db: Option<f64> = None;
    let mut q: Option<f64> = None;

    while i < tokens.len() {
        let key = tokens[i];
        if key.eq_ignore_ascii_case("fc") {
            i += 1;
            let Some(val_tok) = tokens.get(i) else {
                return FilterLine::Invalid;
            };
            let Some((num, mut unit)) = split_number_and_unit(val_tok) else {
                return FilterLine::Invalid;
            };
            i += 1;
            if unit.is_empty()
                && let Some(next_tok) = tokens.get(i)
                && (next_tok.eq_ignore_ascii_case("hz") || next_tok.eq_ignore_ascii_case("khz"))
            {
                unit = next_tok;
                i += 1;
            }
            let mult = if unit.eq_ignore_ascii_case("khz") {
                1000.0
            } else if unit.is_empty() || unit.eq_ignore_ascii_case("hz") {
                1.0
            } else {
                return FilterLine::Invalid;
            };
            freq_hz = Some(num * mult);
        } else if key.eq_ignore_ascii_case("gain") {
            i += 1;
            let Some(val_tok) = tokens.get(i) else {
                return FilterLine::Invalid;
            };
            let Some((num, mut unit)) = split_number_and_unit(val_tok) else {
                return FilterLine::Invalid;
            };
            i += 1;
            if unit.is_empty()
                && let Some(next_tok) = tokens.get(i)
                && next_tok.eq_ignore_ascii_case("db")
            {
                unit = next_tok;
                i += 1;
            }
            if !unit.is_empty() && !unit.eq_ignore_ascii_case("db") {
                return FilterLine::Invalid;
            }
            gain_db = Some(num);
        } else if key.eq_ignore_ascii_case("q") {
            i += 1;
            let Some(val_tok) = tokens.get(i) else {
                return FilterLine::Invalid;
            };
            let Some((num, unit)) = split_number_and_unit(val_tok) else {
                return FilterLine::Invalid;
            };
            if !unit.is_empty() {
                return FilterLine::Invalid;
            }
            i += 1;
            q = Some(num);
        } else if key.eq_ignore_ascii_case("bw") {
            i += 1;
            if tokens.get(i).is_some_and(|t| t.eq_ignore_ascii_case("oct")) {
                i += 1;
            }
            let Some(val_tok) = tokens.get(i) else {
                return FilterLine::Invalid;
            };
            let Some((bw, unit)) = split_number_and_unit(val_tok) else {
                return FilterLine::Invalid;
            };
            if !unit.is_empty() || bw <= 0.0 || !bw.is_finite() {
                return FilterLine::Invalid;
            }
            i += 1;
            let two_bw = 2.0_f64.powf(bw);
            let denom = two_bw - 1.0;
            if denom > 1e-12 {
                q = Some(2.0_f64.powf(bw * 0.5) / denom);
            }
        } else {
            return FilterLine::Invalid;
        }
    }

    let Some(freq) = freq_hz else {
        return FilterLine::Invalid;
    };
    if !freq.is_finite() || freq <= 0.0 {
        return FilterLine::Invalid;
    }

    FilterLine::Band(
        PeqBand {
            enabled,
            filter_type,
            freq_hz: freq,
            gain_db: gain_db.unwrap_or(0.0),
            q: q.unwrap_or_else(|| filter_type.default_q()),
        }
        .sanitized(),
    )
}

fn split_number_and_unit(token: &str) -> Option<(f64, &str)> {
    let bytes = token.as_bytes();
    let mut idx = 0;
    if idx < bytes.len() && (bytes[idx] == b'+' || bytes[idx] == b'-') {
        idx += 1;
    }
    let mut has_digit = false;
    let mut has_sep = false;
    while idx < bytes.len() {
        let b = bytes[idx];
        if b.is_ascii_digit() {
            has_digit = true;
            idx += 1;
        } else if (b == b'.' || b == b',') && !has_sep {
            has_sep = true;
            idx += 1;
        } else {
            break;
        }
    }
    if !has_digit {
        return None;
    }
    let num_str = &token[..idx];
    let unit = &token[idx..];
    let parsed: f64 = if num_str.contains(',') {
        num_str.replace(',', ".").parse().ok()?
    } else {
        num_str.parse().ok()?
    };
    if !parsed.is_finite() {
        return None;
    }
    Some((parsed, unit))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rbj_biquad_responses_match_expected_shapes() {
        let fs = 48_000.0;

        // Peaking: +6 dB at 1 kHz, 0 dB far away.
        let pk = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Pk,
            freq_hz: 1000.0,
            gain_db: 6.0,
            q: 2.0,
        };
        let pk_c = biquad_coeffs(&pk, fs).unwrap();
        assert!((biquad_mag_db(&pk_c, 1000.0, fs) - 6.0).abs() < 1e-3);
        assert!(biquad_mag_db(&pk_c, 20.0, fs).abs() < 0.05);
        assert!(biquad_mag_db(&pk_c, 20_000.0, fs).abs() < 0.1);

        // Low-shelf: +6 dB at 100 Hz boosts bass and stays near 0 dB in treble.
        let ls = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Ls,
            freq_hz: 100.0,
            gain_db: 6.0,
            q: PEQ_DEFAULT_Q,
        };
        let ls_c = biquad_coeffs(&ls, fs).unwrap();
        assert!((biquad_mag_db(&ls_c, 20.0, fs) - 6.0).abs() < 0.15);
        assert!((biquad_mag_db(&ls_c, 100.0, fs) - 3.0).abs() < 0.15);
        assert!(biquad_mag_db(&ls_c, 10_000.0, fs).abs() < 0.05);

        // High-shelf: -6 dB at 4 kHz attenuates treble and leaves bass untouched.
        let hs = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Hs,
            freq_hz: 4000.0,
            gain_db: -6.0,
            q: PEQ_DEFAULT_Q,
        };
        let hs_c = biquad_coeffs(&hs, fs).unwrap();
        assert!(biquad_mag_db(&hs_c, 40.0, fs).abs() < 0.05);
        assert!((biquad_mag_db(&hs_c, 4000.0, fs) + 3.0).abs() < 0.15);
        assert!((biquad_mag_db(&hs_c, 18_000.0, fs) + 6.0).abs() < 0.35);

        // Low-pass: -3 dB at cutoff, flat below, steep roll-off above.
        let lp = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Lp,
            freq_hz: 1000.0,
            gain_db: 99.0, // ignored
            q: std::f64::consts::FRAC_1_SQRT_2,
        };
        let lp_c = biquad_coeffs(&lp, fs).unwrap();
        assert!(biquad_mag_db(&lp_c, 50.0, fs).abs() < 0.05);
        assert!((biquad_mag_db(&lp_c, 1000.0, fs) + 3.01).abs() < 0.05);
        assert!(biquad_mag_db(&lp_c, 10_000.0, fs) < -35.0);

        // High-pass: -3 dB at cutoff, steep cut below, flat above.
        let hp = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Hp,
            freq_hz: 1000.0,
            gain_db: 0.0,
            q: std::f64::consts::FRAC_1_SQRT_2,
        };
        let hp_c = biquad_coeffs(&hp, fs).unwrap();
        assert!(biquad_mag_db(&hp_c, 100.0, fs) < -35.0);
        assert!((biquad_mag_db(&hp_c, 1000.0, fs) + 3.01).abs() < 0.05);
        assert!(biquad_mag_db(&hp_c, 10_000.0, fs).abs() < 0.05);

        // Disabled / Nyquist / zero-gain bands bypass cleanly.
        assert!(biquad_coeffs(&PeqBand { enabled: false, ..pk }, fs).is_none());
        assert!(biquad_coeffs(&PeqBand { gain_db: 0.0, ..pk }, fs).is_none());
        assert!(biquad_coeffs(&PeqBand { freq_hz: 20_000.0, ..pk }, 32_000.0).is_none());
    }

    #[test]
    fn auto_preamp_accounts_for_overlapping_peaks_and_cuts_stay_at_zero() {
        let overlapping = vec![
            PeqBand {
                enabled: true,
                filter_type: PeqFilterType::Pk,
                freq_hz: 1000.0,
                gain_db: 4.0,
                q: 0.7,
            },
            PeqBand {
                enabled: true,
                filter_type: PeqFilterType::Pk,
                freq_hz: 1100.0,
                gain_db: 4.0,
                q: 0.7,
            },
        ];
        let preamp = effective_preamp_db(0.0, true, &overlapping);
        assert!((-8.1..=-7.5).contains(&preamp), "got {preamp}");

        let cut_only = vec![PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Pk,
            freq_hz: 500.0,
            gain_db: -6.0,
            q: 1.4,
        }];
        assert_eq!(effective_preamp_db(0.0, true, &cut_only), 0.0);
        assert_eq!(effective_preamp_db(-3.5, false, &overlapping), -3.5);
    }

    #[test]
    fn parse_and_format_apo_handles_autoeq_oratory_bw_oct_glued_and_disabled() {
        let input = "\
            # AutoEQ example\n\
            Preamp: -6,4 dB\n\
            Filter 1: ON LSC Fc 105Hz Gain 5.4dB Q 0.71\n\
            Filter 2: OFF PK Fc 1.5 kHz Gain -3.0 dB BW Oct 1.0\n\
            Filter: ON HSC Fc 10000 Hz Gain -2.0 dB\n\
            Filter 4: ON HPQ Fc 30 Hz Q 0.707\n\
            Filter 5: ON NONE\n\
            GraphicEQ: 25 0; 40 -1\n";

        let res = parse_apo(input).unwrap();
        assert_eq!(res.preamp_db, Some(-6.4));
        assert_eq!(res.skipped_lines, 1);
        assert_eq!(res.bands.len(), 4);

        assert!(res.bands[0].enabled);
        assert_eq!(res.bands[0].filter_type, PeqFilterType::Ls);
        assert_eq!(res.bands[0].freq_hz, 105.0);
        assert_eq!(res.bands[0].gain_db, 5.4);
        assert!((res.bands[0].q - 0.71).abs() < 1e-6);

        assert!(!res.bands[1].enabled);
        assert_eq!(res.bands[1].filter_type, PeqFilterType::Pk);
        assert_eq!(res.bands[1].freq_hz, 1500.0);
        assert_eq!(res.bands[1].gain_db, -3.0);
        assert!((res.bands[1].q - std::f64::consts::SQRT_2).abs() < 1e-4);

        assert_eq!(res.bands[2].filter_type, PeqFilterType::Hs);
        assert_eq!(res.bands[2].q, PEQ_DEFAULT_Q);

        assert_eq!(res.bands[3].filter_type, PeqFilterType::Hp);
        assert_eq!(res.bands[3].freq_hz, 30.0);
        assert_eq!(res.bands[3].gain_db, 0.0);

        let exported = format_apo(-6.4, &res.bands);
        let round = parse_apo(&exported).unwrap();
        assert_eq!(round.preamp_db, Some(-6.4));
        assert_eq!(round.bands.len(), 4);
        assert_eq!(round.skipped_lines, 0);
        assert!(!round.bands[1].enabled);
    }

    #[test]
    fn parse_apo_rejects_empty_and_oversized_inputs() {
        assert!(parse_apo("# only a comment\n\n").is_err());
        let huge = "Filter 1: ON PK Fc 100 Hz Gain 1 dB Q 1\n".repeat(10_000);
        assert!(huge.len() > MAX_APO_TEXT_BYTES);
        assert!(parse_apo(&huge).is_err());
    }

    #[test]
    fn sanitizers_clamp_and_dedupe_profiles() {
        let band = PeqBand {
            enabled: true,
            filter_type: PeqFilterType::Lp,
            freq_hz: 99_999.0,
            gain_db: 15.0,
            q: f64::NAN,
        }
        .sanitized();
        assert_eq!(band.freq_hz, PEQ_MAX_FREQ_HZ);
        assert_eq!(band.gain_db, 0.0);
        assert_eq!(band.q, PEQ_DEFAULT_Q);

        let profiles = sanitize_peq_profiles([
            PeqProfile { name: "   ".into(), preamp_db: 0.0, bands: vec![] },
            PeqProfile { name: "HD600".into(), preamp_db: -2.0, bands: vec![] },
            PeqProfile { name: "IE600".into(), preamp_db: -4.0, bands: vec![] },
            PeqProfile { name: " hd600 ".into(), preamp_db: -5.5, bands: vec![] },
        ]);
        assert_eq!(profiles.len(), 2);
        assert_eq!(profiles[0].name, "IE600");
        assert_eq!(profiles[1].name, "hd600");
        assert_eq!(profiles[1].preamp_db, -5.5);
    }

    #[test]
    fn parse_apo_counts_excess_bands_as_skipped_lines() {
        let mut lines = String::from("Preamp: -1.0 dB\n");
        for i in 1..=(MAX_PEQ_BANDS + 3) {
            lines.push_str(&format!(
                "Filter {i}: ON PK Fc {} Hz Gain 1.0 dB Q 1.0\n",
                50 + i * 10
            ));
        }
        let parsed = parse_apo(&lines).unwrap();
        assert_eq!(parsed.bands.len(), MAX_PEQ_BANDS);
        assert_eq!(parsed.skipped_lines, 3);
    }
}
