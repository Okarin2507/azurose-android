use crate::PlayStats;

#[derive(Debug, Default)]
pub struct PlayTracker {
    track_id: Option<String>,
    heard_seconds: f64,
    last_pos: Option<f64>,
    recorded: bool,
    /// The finished listen of this play was handed out by [`PlayTracker::take_finished`].
    taken: bool,
}

impl PlayTracker {
    pub fn reset(&mut self, track_id: Option<String>) {
        self.track_id = track_id;
        self.heard_seconds = 0.0;
        // A track starts at 0: the time before the first poll counts. A start further in (restored
        // session, resume) is a jump and is ignored like a seek.
        self.last_pos = Some(0.0);
        self.recorded = false;
        self.taken = false;
    }

    /// Listening time needed: the play threshold less one poll gap, since the polls never land exactly
    /// on the end (short tracks have to be heard in full, which the summed poll deltas never reach).
    fn needed(duration: f64) -> f64 {
        let full = PlayStats::threshold(duration);
        (full - Self::POLL_SLACK_S).max(full * 0.5)
    }

    /// The longest position poll interval (power-saver tier).
    const POLL_SLACK_S: f64 = 1.0;

    /// Accumulates active listening time without letting seeks trigger spurious play counts.
    /// Returns the track id once per play, when it counts as played.
    pub fn on_time_pos(&mut self, pos: f64, duration: f64, is_playing: bool) -> Option<String> {
        let id = self.track_id.as_ref()?;
        if !is_playing {
            self.last_pos = Some(pos);
            return None;
        }
        // Keep accumulating after the play was counted: the listen history wants the full time.
        if let Some(prev) = self.last_pos {
            let delta = pos - prev;
            if delta > 0.0 && delta <= 2.5 {
                self.heard_seconds += delta;
            }
        }
        self.last_pos = Some(pos);
        if !self.recorded && self.heard_seconds >= Self::needed(duration) {
            self.recorded = true;
            Some(id.clone())
        } else {
            None
        }
    }

    /// `(track_id, heard_seconds)` of the current play iff it was counted and not yet taken.
    pub fn take_finished(&mut self) -> Option<(String, f64)> {
        let finished = self.peek_finished()?;
        self.taken = true;
        Some(finished)
    }

    /// Like [`Self::take_finished`] without taking it (a checkpoint of a play still running).
    pub fn peek_finished(&self) -> Option<(String, f64)> {
        if !self.recorded || self.taken {
            return None;
        }
        Some((self.track_id.clone()?, self.heard_seconds))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn play(t: &mut PlayTracker, from: f64, secs: u32) -> usize {
        let mut counted = 0;
        for i in 1..=secs {
            if t.on_time_pos(from + i as f64, 100.0, true).is_some() {
                counted += 1;
            }
        }
        counted
    }

    #[test]
    fn counts_once_and_keeps_accumulating() {
        let mut t = PlayTracker::default();
        t.reset(Some("/a.flac".into()));
        assert!(t.take_finished().is_none());
        assert_eq!(play(&mut t, 0.0, 80), 1);
        assert_eq!(t.peek_finished().map(|(id, _)| id).as_deref(), Some("/a.flac"));
        let (id, heard) = t.take_finished().unwrap();
        assert_eq!(id, "/a.flac");
        assert!((heard - 80.0).abs() < 1e-6);
        // Already taken.
        assert!(t.take_finished().is_none());
        assert!(t.peek_finished().is_none());
        // Time after the count still accumulates, but the play is not counted again.
        assert_eq!(play(&mut t, 80.0, 10), 0);
    }

    #[test]
    fn heard_includes_time_after_count_and_ignores_pause_and_seek() {
        let mut t = PlayTracker::default();
        t.reset(Some("/a.flac".into()));
        assert_eq!(play(&mut t, 0.0, 60), 1);
        assert!(t.on_time_pos(61.0, 100.0, false).is_none());
        // Seek (large jump) adds nothing; then 4 s more.
        t.on_time_pos(10.0, 100.0, true);
        play(&mut t, 10.0, 4);
        let (_, heard) = t.take_finished().unwrap();
        assert!((heard - 64.0).abs() < 1e-6, "heard {heard}");
    }

    #[test]
    fn reset_clears_taken_and_unrecorded_play_is_not_finished() {
        let mut t = PlayTracker::default();
        t.reset(Some("/a.flac".into()));
        play(&mut t, 0.0, 5);
        assert!(t.take_finished().is_none());
        play(&mut t, 5.0, 75);
        assert!(t.take_finished().is_some());
        t.reset(Some("/b.flac".into()));
        play(&mut t, 0.0, 80);
        assert_eq!(t.take_finished().unwrap().0, "/b.flac");
    }
}
