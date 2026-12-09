use std::collections::HashSet;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use azurose_core::library::LibraryStore;
use azurose_core::settings::KEY_SAF_TREES;
use azurose_core::{
    AppSettings, CollectionsData, CollectionsStore, PlayStats, ensure_default_smart_playlists,
};
use serde_json::Value;

use super::{LibraryData, AzuroseEngine};
use crate::error::EngineError;

impl AzuroseEngine {
    /// Load, change and save the collections under the collections lock (no lost updates).
    pub(crate) fn update_collections(&self, change: impl FnOnce(&mut CollectionsData)) {
        self.update_collections_if(|d| {
            change(d);
            true
        });
    }

    /// Like [`Self::update_collections`], but the closure says whether it changed anything: when it
    /// did not, the file is left untouched.
    pub(crate) fn update_collections_if(&self, change: impl FnOnce(&mut CollectionsData) -> bool) {
        let _guard = self.collections_lock.lock().unwrap_or_else(|p| p.into_inner());
        let mut data = CollectionsStore::load();
        let defaults_created = ensure_default_smart_playlists(&mut data);
        if change(&mut data) || defaults_created {
            match CollectionsStore::try_save(&data) {
                Ok(()) => self.store_collections(&data),
                Err(e) => azurose_core::error_log::write(
                    "collections",
                    &format!("could not save native-collections.json: {e}"),
                ),
            }
        }
    }

    /// Like [`Self::update_collections_if`], but a failed write is returned instead of only logged,
    /// and `after_save` runs under the collections lock once `native-collections.json` is on disk:
    /// callers that delete files depending on the saved state (playlist covers) must know whether
    /// the new state is on disk and inspect surviving references atomically. `Ok(true)` = changed and saved.
    pub(crate) fn update_collections_checked<T>(
        &self,
        change: impl FnOnce(&mut CollectionsData) -> Option<T>,
        after_save: impl FnOnce(&CollectionsData, T),
    ) -> Result<bool, EngineError> {
        let _guard = self.collections_lock.lock().unwrap_or_else(|p| p.into_inner());
        let mut data = CollectionsStore::load();
        let defaults_created = ensure_default_smart_playlists(&mut data);
        let Some(token) = change(&mut data) else {
            if defaults_created && CollectionsStore::try_save(&data).is_ok() {
                self.store_collections(&data);
            }
            return Ok(false);
        };
        CollectionsStore::try_save(&data).map_err(|e| {
            azurose_core::error_log::write("collections", &format!("could not save native-collections.json: {e}"));
            EngineError::Library(format!("could not save collections: {e}"))
        })?;
        self.store_collections(&data);
        after_save(&data, token);
        Ok(true)
    }

    pub(crate) fn update_settings_field(&self, change: impl FnOnce(&mut AppSettings)) {
        self.update_settings(change);
    }

    /// Load, change and save the settings under the settings lock (no lost updates).
    pub(super) fn update_settings(&self, change: impl FnOnce(&mut AppSettings)) {
        let _guard = self.settings_lock.lock().unwrap_or_else(|p| p.into_inner());
        let mut s = AppSettings::load();
        change(&mut s);
        s.save();
    }

    pub(super) fn update_saf_trees(&self, change: impl FnOnce(&mut Vec<String>)) {
        self.update_settings(|s| {
            let mut trees: Vec<String> = s
                .extra
                .get(KEY_SAF_TREES)
                .and_then(Value::as_array)
                .map(|a| a.iter().filter_map(|v| v.as_str().map(str::to_owned)).collect())
                .unwrap_or_default();
            change(&mut trees);
            s.extra.insert(
                KEY_SAF_TREES.to_owned(),
                Value::Array(trees.into_iter().map(Value::String).collect()),
            );
        });
    }

    pub(crate) fn invalidate_cache(&self) {
        self.invalidate();
    }

    /// Drops the library and the derived stats/collections caches: call after any write that can
    /// change the library (scan, delete, cover/ReplayGain edits).
    pub(super) fn invalidate(&self) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        *self.cache.write().unwrap_or_else(|p| p.into_inner()) = None;
        self.invalidate_stats_cache();
        self.invalidate_collections_cache();
    }

    /// A play was recorded: the next sort/smart evaluation reloads `native-stats.json`.
    pub(crate) fn invalidate_stats_cache(&self) {
        self.stats_generation.fetch_add(1, Ordering::SeqCst);
        *self.stats_cache.write().unwrap_or_else(|p| p.into_inner()) = None;
    }

    /// `native-collections.json` changed: the next reader reloads it.
    pub(crate) fn invalidate_collections_cache(&self) {
        *self.collections_cache.write().unwrap_or_else(|p| p.into_inner()) = None;
    }

    pub(crate) fn scan_running(&self) -> bool {
        self.scanning.load(Ordering::SeqCst)
    }

    /// The play stats, parsed once per invalidation (instead of once per sort/smart playlist).
    pub(crate) fn play_stats(&self) -> Arc<PlayStats> {
        if let Some(stats) = self.stats_cache.read().unwrap_or_else(|p| p.into_inner()).as_ref() {
            return Arc::clone(stats);
        }
        let stats_gen = self.stats_generation.load(Ordering::SeqCst);
        let stats = Arc::new(PlayStats::load_locked());
        let mut cache = self.stats_cache.write().unwrap_or_else(|p| p.into_inner());
        // If a play/import invalidated stats while we were reading disk, serve our snapshot but do
        // not overwrite the cache with stale data.
        if self.stats_generation.load(Ordering::SeqCst) == stats_gen {
            *cache = Some(Arc::clone(&stats));
        }
        stats
    }

    /// The collections, parsed once per invalidation. Creates the default smart playlists (a
    /// write) on first access, exactly like [`Self::load_collections`] always did.
    pub(crate) fn collections(&self) -> Arc<CollectionsData> {
        if let Some(data) = self.collections_cache.read().unwrap_or_else(|p| p.into_inner()).as_ref() {
            return Arc::clone(data);
        }
        // Creating the default smart playlists is a write: hold the same lock as every other edit.
        let _guard = self.collections_lock.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(data) = self.collections_cache.read().unwrap_or_else(|p| p.into_inner()).as_ref() {
            return Arc::clone(data);
        }
        let mut data = CollectionsStore::load();
        if ensure_default_smart_playlists(&mut data) {
            CollectionsStore::save(&data);
        }
        let data = Arc::new(data);
        *self.collections_cache.write().unwrap_or_else(|p| p.into_inner()) = Some(Arc::clone(&data));
        data
    }

    pub(crate) fn store_collections(&self, data: &CollectionsData) {
        *self.collections_cache.write().unwrap_or_else(|p| p.into_inner()) = Some(Arc::new(data.clone()));
    }

    /// Drops only the specifically deleted track ids from collections and play stats, leaving
    /// unrelated desktop-backup IDs (awaiting post-scan remap) and case-variant stats for
    /// surviving tracks intact.
    pub(crate) fn prune_deleted_track_ids(&self, deleted: &HashSet<String>) {
        let deleted_lower: HashSet<String> =
            deleted.iter().map(|id| id.to_ascii_lowercase()).collect();

        self.update_collections_if(|collections| {
            let mut changed = false;
            let liked_before = collections.liked.len();
            collections.liked.retain(|id| !deleted.contains(id));
            changed |= collections.liked.len() != liked_before;
            for playlist in &mut collections.playlists {
                let before = playlist.track_ids.len();
                playlist.track_ids.retain(|id| !deleted.contains(id));
                changed |= playlist.track_ids.len() != before;
            }
            changed
        });

        let mut stats_changed = false;
        PlayStats::with_lock(|stats| {
            let before = stats.tracks.len();
            stats
                .tracks
                .retain(|id, _| !deleted_lower.contains(&id.to_ascii_lowercase()));
            stats_changed = stats.tracks.len() != before;
            if stats_changed {
                stats.invalidate_index();
                stats.save();
            }
        });
        if stats_changed {
            self.invalidate_stats_cache();
        }
    }

    pub(crate) fn library(&self) -> Result<Arc<LibraryData>, EngineError> {
        if let Some(data) = self.cached() {
            return Ok(data);
        }
        // One loader at a time: callers that missed the cache together wait here and then find
        // the freshly loaded data instead of all parsing `library.json`.
        let _load = self.load_lock.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(data) = self.cached() {
            return Ok(data);
        }
        let generation = self.generation.load(Ordering::SeqCst);
        let albums = LibraryStore::load()?;
        let data = Arc::new(LibraryData::new(
            generation,
            albums,
            LibraryStore::restored_from_backup(),
        ));
        let mut cache = self.cache.write().unwrap_or_else(|p| p.into_inner());
        // A scan/delete finished while we were reading the file: serve our data but do not keep it.
        if self.generation.load(Ordering::SeqCst) == generation {
            *cache = Some(Arc::clone(&data));
        }
        Ok(data)
    }

    fn cached(&self) -> Option<Arc<LibraryData>> {
        self.cache.read().unwrap_or_else(|p| p.into_inner()).as_ref().map(Arc::clone)
    }
}
