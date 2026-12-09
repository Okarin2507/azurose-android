//! Pure audio-effect exports shared with Kotlin: parametric EQ (APO parse/format, headroom
//! preamp, response curve), equal-power crossfade gains, and ReplayGain factor/dB.

use azurose_core::{
    PeqBand, PeqFilterType, PeqProfile, effective_preamp_db, format_apo, parse_apo,
    response_curve_db,
};

use crate::dto::TrackInfo;
use crate::error::EngineError;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PeqFilterTypeDto {
    Pk,
    Ls,
    Hs,
    Lp,
    Hp,
}

impl From<PeqFilterType> for PeqFilterTypeDto {
    fn from(v: PeqFilterType) -> Self {
        match v {
            PeqFilterType::Pk => Self::Pk,
            PeqFilterType::Ls => Self::Ls,
            PeqFilterType::Hs => Self::Hs,
            PeqFilterType::Lp => Self::Lp,
            PeqFilterType::Hp => Self::Hp,
        }
    }
}

impl From<PeqFilterTypeDto> for PeqFilterType {
    fn from(v: PeqFilterTypeDto) -> Self {
        match v {
            PeqFilterTypeDto::Pk => Self::Pk,
            PeqFilterTypeDto::Ls => Self::Ls,
            PeqFilterTypeDto::Hs => Self::Hs,
            PeqFilterTypeDto::Lp => Self::Lp,
            PeqFilterTypeDto::Hp => Self::Hp,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct PeqBandDto {
    pub enabled: bool,
    pub filter_type: PeqFilterTypeDto,
    pub freq_hz: f64,
    pub gain_db: f64,
    pub q: f64,
}

impl From<PeqBand> for PeqBandDto {
    fn from(v: PeqBand) -> Self {
        Self {
            enabled: v.enabled,
            filter_type: v.filter_type.into(),
            freq_hz: v.freq_hz,
            gain_db: v.gain_db,
            q: v.q,
        }
    }
}

impl From<PeqBandDto> for PeqBand {
    fn from(v: PeqBandDto) -> Self {
        Self {
            enabled: v.enabled,
            filter_type: v.filter_type.into(),
            freq_hz: v.freq_hz,
            gain_db: v.gain_db,
            q: v.q,
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct PeqProfileDto {
    pub name: String,
    pub preamp_db: f64,
    pub bands: Vec<PeqBandDto>,
}

impl From<PeqProfile> for PeqProfileDto {
    fn from(v: PeqProfile) -> Self {
        Self {
            name: v.name,
            preamp_db: v.preamp_db,
            bands: v.bands.into_iter().map(Into::into).collect(),
        }
    }
}

impl From<PeqProfileDto> for PeqProfile {
    fn from(v: PeqProfileDto) -> Self {
        Self {
            name: v.name,
            preamp_db: v.preamp_db,
            bands: v.bands.into_iter().map(Into::into).collect(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct PeqApoImportDto {
    pub preamp_db: Option<f64>,
    pub bands: Vec<PeqBandDto>,
    pub skipped_lines: u32,
}

#[uniffi::export]
pub fn peq_parse_apo(text: String) -> Result<PeqApoImportDto, EngineError> {
    let parsed = parse_apo(&text).map_err(EngineError::InvalidArgument)?;
    Ok(PeqApoImportDto {
        preamp_db: parsed.preamp_db,
        bands: parsed.bands.into_iter().map(Into::into).collect(),
        skipped_lines: parsed.skipped_lines.min(u32::MAX as usize) as u32,
    })
}

#[uniffi::export]
pub fn peq_format_apo(preamp_db: f64, bands: Vec<PeqBandDto>) -> String {
    let core_bands: Vec<PeqBand> = bands.into_iter().map(Into::into).collect();
    format_apo(preamp_db, &core_bands)
}

#[uniffi::export]
pub fn peq_effective_preamp_db(preamp_db: f64, auto_preamp: bool, bands: Vec<PeqBandDto>) -> f64 {
    let core_bands: Vec<PeqBand> = bands.into_iter().map(Into::into).collect();
    effective_preamp_db(preamp_db, auto_preamp, &core_bands)
}

#[uniffi::export]
pub fn peq_response_curve(
    preamp_db: f64,
    auto_preamp: bool,
    bands: Vec<PeqBandDto>,
    points: u32,
) -> Vec<f64> {
    let core_bands: Vec<PeqBand> = bands.into_iter().map(Into::into).collect();
    response_curve_db(preamp_db, auto_preamp, &core_bands, points as usize)
}

/// Gains of the two players at `t` (0..1) through an equal-power crossfade: the same curve the
/// desktop build uses, so the fade sounds identical.
#[derive(Debug, Clone, uniffi::Record)]
pub struct CrossfadeGains {
    pub fade_out: f64,
    pub fade_in: f64,
}

#[uniffi::export]
pub fn crossfade_gains(t: f64) -> CrossfadeGains {
    let (fade_out, fade_in) = azurose_core::CrossfadeMath::equal_power_gains(t, 1.0);
    CrossfadeGains { fade_out, fade_in }
}

/// Linear gain for the track under `mode` (`"no"`, `"track"`, `"album"`), peak-limited.
#[uniffi::export]
pub fn replay_gain_factor(mode: String, track: TrackInfo) -> f32 {
    track.replay_gain().factor(&mode)
}

/// Peak-limited ReplayGain offset in dB for the track under `mode` (`"no"`, `"track"`, `"album"`).
/// Used to apply ReplayGain through the USB DAC's hardware Feature Unit in bit-perfect mode.
#[uniffi::export]
pub fn replay_gain_db(mode: String, track: TrackInfo) -> f32 {
    track.replay_gain().gain_db(&mode)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn peq_ffi_parse_preamp_and_curve_work_end_to_end() {
        let apo = "Preamp: -4.2 dB\nFilter 1: ON PK Fc 1000 Hz Gain 5.0 dB Q 1.5\n";
        let parsed = peq_parse_apo(apo.to_owned()).unwrap();
        assert_eq!(parsed.preamp_db, Some(-4.2));
        assert_eq!(parsed.bands.len(), 1);
        assert_eq!(parsed.skipped_lines, 0);

        let eff_auto = peq_effective_preamp_db(-4.2, true, parsed.bands.clone());
        assert!((eff_auto + 5.0).abs() <= 0.1, "got {eff_auto}");
        let eff_manual = peq_effective_preamp_db(-4.2, false, parsed.bands.clone());
        assert_eq!(eff_manual, -4.2);

        let curve = peq_response_curve(-4.2, false, parsed.bands.clone(), 64);
        assert_eq!(curve.len(), 64);
        let peak = curve.iter().copied().fold(f64::NEG_INFINITY, f64::max);
        assert!(peak > 0.0 && peak < 1.0, "expected +5 - 4.2 = +0.8 dB peak, got {peak}");

        let formatted = peq_format_apo(-4.2, parsed.bands);
        assert!(formatted.contains("Preamp: -4.2 dB"));
        assert!(formatted.contains("Filter 1: ON PK Fc 1000 Hz Gain 5.0 dB Q 1.5"));
    }

    #[test]
    fn peq_parse_apo_surfaces_invalid_argument() {
        assert!(matches!(
            peq_parse_apo("# empty".to_owned()),
            Err(EngineError::InvalidArgument(_))
        ));
    }
}
