//! The live listening history of one app process: the loaded [`ListenStore`] plus the single
//! worker thread that writes it.
//!
//! Every change (a finished listen, a pending-listen checkpoint, an import merge, a clear, a
//! backup restore) is a message to one worker, so disk writes happen in the order they were
//! made and never on the caller's thread: the player calls [`ListenHistory::record`] from the
//! main thread. The worker loads the history before its first change, so a listen can never be
//! appended to a file that is then loaded on top of it (the desktop build needs a buffer for
//! that).
//!
//! Readers ([`ListenHistory::snapshot`]) get a cheap `Arc` of the store; the worker swaps in a
//! new one after each change (`Arc::make_mut` copies only while a reader still holds the old
//! snapshot).
//!
//! **Crash safety.** Year files are appended (a torn last line is skipped on load) or rewritten
//! atomically with a `.bak`. A listen that already counted as a play but has not finished yet
//! (the track is still playing) is checkpointed to `pending.json`; if the process dies before
//! it is finished, the next load merges it in. Same-source dedupe makes that idempotent.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU8, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::store::{ListenStore, MergeReport};
use super::{Listen, ListenSource};

/// The not-yet-finished listen of the playing track (see the module docs).
pub const PENDING_FILE: &str = "pending.json";

enum Msg {
    Append(Box<Listen>),
    Pending(Option<Box<Listen>>),
    Merge {
        listens: Vec<Listen>,
        epoch: u64,
        reply: Sender<io::Result<Option<MergeReport>>>,
    },
    Replace {
        listens: Vec<Listen>,
        reply: Sender<io::Result<MergeReport>>,
    },
    Clear {
        source: Option<ListenSource>,
        reply: Sender<io::Result<()>>,
    },
    Flush(Sender<()>),
}

struct Shared {
    dir: PathBuf,
    /// `None` until the history is first needed.
    store: Mutex<Option<Arc<ListenStore>>>,
    /// Bumped by every clear: an import that started before it is discarded.
    epoch: AtomicU64,
    /// Bumped by every change the UI may want to show.
    revision: AtomicU64,
    /// 0 = not read yet, 1 = on, 2 = off.
    enabled: AtomicU8,
    enabled_loader: fn() -> bool,
}

/// See the module docs. One per process (owned by the FFI engine).
pub struct ListenHistory {
    shared: Arc<Shared>,
    tx: Mutex<Option<Sender<Msg>>>,
}

impl ListenHistory {
    /// `enabled_loader` reads the "track listening history" setting the first time it is needed;
    /// afterwards [`Self::set_enabled`] keeps it current.
    pub fn new(dir: PathBuf, enabled_loader: fn() -> bool) -> Self {
        Self {
            shared: Arc::new(Shared {
                dir,
                store: Mutex::new(None),
                epoch: AtomicU64::new(0),
                revision: AtomicU64::new(0),
                enabled: AtomicU8::new(0),
                enabled_loader,
            }),
            tx: Mutex::new(None),
        }
    }

    pub fn dir(&self) -> &Path {
        &self.shared.dir
    }

    /// Whether new local listens are recorded.
    pub fn is_enabled(&self) -> bool {
        self.shared.enabled()
    }

    pub fn set_enabled(&self, on: bool) {
        self.shared.enabled.store(if on { 1 } else { 2 }, Ordering::SeqCst);
    }

    /// Forget the cached setting (the settings file was replaced, e.g. by a backup restore).
    pub fn reload_enabled(&self) {
        self.shared.enabled.store(0, Ordering::SeqCst);
    }

    /// Changes whenever the history changes (for the UI to know a summary is stale).
    pub fn revision(&self) -> u64 {
        self.shared.revision.load(Ordering::SeqCst)
    }

    /// The current clear generation; pass it back to [`Self::merge`].
    pub fn epoch(&self) -> u64 {
        self.shared.epoch.load(Ordering::SeqCst)
    }

    /// Records a finished local listen. Never blocks: the worker writes it.
    pub fn record(&self, listen: Listen) {
        self.send(Msg::Append(Box::new(listen)));
    }

    /// Checkpoints the playing track's counted-but-unfinished listen (`None` removes it).
    pub fn set_pending(&self, listen: Option<Listen>) {
        self.send(Msg::Pending(listen.map(Box::new)));
    }

    /// The loaded history (loads it on first use; blocking).
    pub fn snapshot(&self) -> Arc<ListenStore> {
        self.shared.ensure_loaded()
    }

    /// Merges imported listens; `None` when a clear happened since `epoch` was read (the import
    /// is dropped instead of bringing cleared listens back). Blocking.
    pub fn merge(&self, listens: Vec<Listen>, epoch: u64) -> io::Result<Option<MergeReport>> {
        let (reply, rx) = mpsc::channel();
        self.send(Msg::Merge { listens, epoch, reply });
        rx.recv().map_err(|_| worker_gone())?
    }

    /// Replaces the whole history with `listens` (a backup restored in Replace mode). Blocking.
    pub fn replace(&self, listens: Vec<Listen>) -> io::Result<MergeReport> {
        let (reply, rx) = mpsc::channel();
        self.send(Msg::Replace { listens, reply });
        rx.recv().map_err(|_| worker_gone())?
    }

    /// Deletes every listen, or only those from `source`. Blocking.
    pub fn clear(&self, source: Option<ListenSource>) -> io::Result<()> {
        let (reply, rx) = mpsc::channel();
        self.send(Msg::Clear { source, reply });
        rx.recv().map_err(|_| worker_gone())?
    }

    /// Waits (at most `timeout`) until every change sent so far is on disk.
    pub fn flush(&self, timeout: Duration) -> bool {
        let (reply, rx) = mpsc::channel();
        self.send(Msg::Flush(reply));
        rx.recv_timeout(timeout).is_ok()
    }

    fn send(&self, msg: Msg) {
        let mut tx = self.tx.lock().unwrap_or_else(|p| p.into_inner());
        let msg = match tx.as_ref() {
            Some(t) => match t.send(msg) {
                Ok(()) => return,
                // The worker is gone (a panic): start a new one with the same message.
                Err(mpsc::SendError(msg)) => msg,
            },
            None => msg,
        };
        let (new_tx, rx) = mpsc::channel();
        let shared = Arc::clone(&self.shared);
        let spawned = std::thread::Builder::new()
            .name("azurose-listens".into())
            .spawn(move || worker(shared, rx));
        if let Err(e) = spawned {
            crate::error_log::write("listens", &format!("cannot start the history writer: {e}"));
            return;
        }
        let _ = new_tx.send(msg);
        *tx = Some(new_tx);
    }
}

fn worker_gone() -> io::Error {
    io::Error::other("the listening-history writer stopped")
}

fn log_err(what: &str, r: io::Result<()>) {
    if let Err(e) = r {
        crate::error_log::write("listens", &format!("{what}: {e}"));
    }
}

fn worker(shared: Arc<Shared>, rx: Receiver<Msg>) {
    while let Ok(msg) = rx.recv() {
        // Load (and recover a crashed session's checkpoint) before any change, so a new
        // checkpoint never overwrites an unrecovered one and nothing is appended twice.
        shared.ensure_loaded();
        match msg {
            Msg::Append(listen) => {
                if shared.enabled() {
                    log_err("appending a listen", ListenStore::append_to_disk(&shared.dir, &listen));
                    shared.update(|s| {
                        s.push_local(*listen);
                    });
                }
                log_err("removing the pending listen", remove_if_exists(&shared.pending_path()));
            }
            Msg::Pending(listen) => {
                let path = shared.pending_path();
                let r = match listen {
                    Some(l) if shared.enabled() => write_pending(&shared.dir, &path, &l),
                    _ => remove_if_exists(&path),
                };
                log_err("saving the pending listen", r);
            }
            Msg::Merge { listens, epoch, reply } => {
                let store = shared.ensure_loaded();
                if shared.epoch.load(Ordering::SeqCst) != epoch {
                    let _ = reply.send(Ok(None));
                    continue;
                }
                // The worker is the only writer: merging into a private copy and swapping it in
                // keeps readers unblocked for the whole merge. The copy is swapped in only once
                // it is on disk, so a failed write reports an error instead of a lost import.
                let mut merged = ListenStore::clone(&store);
                drop(store);
                let report = merged.merge(listens);
                let saved = merged.save_years(&shared.dir, &report.years);
                if saved.is_ok() {
                    shared.replace_store(merged);
                }
                let _ = reply.send(saved.map(|()| Some(report)));
            }
            Msg::Replace { listens, reply } => {
                shared.epoch.fetch_add(1, Ordering::SeqCst);
                // The checkpoint belongs to the history being replaced.
                let r = ListenStore::clear(&shared.dir)
                    .and_then(|()| remove_if_exists(&shared.pending_path()))
                    .and_then(|()| {
                        let mut fresh = ListenStore::new();
                        let report = fresh.merge(listens);
                        // Swapped in even if the write fails: the old files may already be gone.
                        let saved = fresh.save_years(&shared.dir, &report.years);
                        shared.replace_store(fresh);
                        saved.map(|()| report)
                    });
                let _ = reply.send(r);
            }
            Msg::Clear { source, reply } => {
                shared.epoch.fetch_add(1, Ordering::SeqCst);
                let r = match source {
                    None => {
                        let r = ListenStore::clear(&shared.dir).and_then(|()| remove_if_exists(&shared.pending_path()));
                        shared.update(ListenStore::clear_memory);
                        r
                    }
                    Some(src) => {
                        let mut kept = ListenStore::clone(&shared.ensure_loaded());
                        let years = kept.remove_source(src);
                        let saved = if years.is_empty() { Ok(()) } else { kept.save_years(&shared.dir, &years) };
                        if saved.is_ok() {
                            shared.replace_store(kept);
                        }
                        // The checkpoint is always a local listen.
                        if src == ListenSource::Local {
                            saved.and_then(|()| remove_if_exists(&shared.pending_path()))
                        } else {
                            saved
                        }
                    }
                };
                let _ = reply.send(r);
            }
            Msg::Flush(reply) => {
                let _ = reply.send(());
            }
        }
    }
}

impl Shared {
    fn enabled(&self) -> bool {
        match self.enabled.load(Ordering::SeqCst) {
            1 => true,
            2 => false,
            _ => {
                let on = (self.enabled_loader)();
                // Only fill in "unknown": a concurrent `set_enabled` wins.
                let _ = self.enabled.compare_exchange(0, if on { 1 } else { 2 }, Ordering::SeqCst, Ordering::SeqCst);
                on
            }
        }
    }

    fn pending_path(&self) -> PathBuf {
        self.dir.join(PENDING_FILE)
    }

    fn ensure_loaded(&self) -> Arc<ListenStore> {
        let mut slot = self.store.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(store) = slot.as_ref() {
            return Arc::clone(store);
        }
        let mut store = ListenStore::load_from(&self.dir);
        self.recover_pending(&mut store);
        let store = Arc::new(store);
        *slot = Some(Arc::clone(&store));
        self.revision.fetch_add(1, Ordering::SeqCst);
        store
    }

    /// A listen checkpointed before the process died: merged in (a no-op when it was appended
    /// after all), then the checkpoint is removed.
    fn recover_pending(&self, store: &mut ListenStore) {
        let path = self.pending_path();
        let Ok(text) = fs::read_to_string(&path) else {
            return;
        };
        if let Ok(listen) = serde_json::from_str::<Listen>(&text)
            && listen.src == ListenSource::Local
            && self.enabled()
        {
            let report = store.merge(vec![listen.clone()]);
            if report.added > 0 {
                log_err("recovering the pending listen", ListenStore::append_to_disk(&self.dir, &listen));
            }
        }
        log_err("removing the pending listen", remove_if_exists(&path));
    }

    fn update(&self, change: impl FnOnce(&mut ListenStore)) {
        let mut slot = self.store.lock().unwrap_or_else(|p| p.into_inner());
        let store = slot.get_or_insert_with(|| Arc::new(ListenStore::new()));
        change(Arc::make_mut(store));
        self.revision.fetch_add(1, Ordering::SeqCst);
    }

    fn replace_store(&self, store: ListenStore) {
        *self.store.lock().unwrap_or_else(|p| p.into_inner()) = Some(Arc::new(store));
        self.revision.fetch_add(1, Ordering::SeqCst);
    }
}

fn remove_if_exists(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

fn write_pending(dir: &Path, path: &Path, listen: &Listen) -> io::Result<()> {
    fs::create_dir_all(dir)?;
    let bytes = serde_json::to_vec(listen).map_err(io::Error::other)?;
    crate::fsutil::write_atomic(path, &bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::testing::TempDir;

    fn on() -> bool {
        true
    }

    fn off() -> bool {
        false
    }

    fn local(ts: i64, title: &str) -> Listen {
        Listen {
            ts,
            ms: 200_000,
            title: title.into(),
            artist: "Artist".into(),
            dur: 240_000,
            id: Some(format!("/m/{title}.flac")),
            src: ListenSource::Local,
            ..Default::default()
        }
    }

    const T0: i64 = 1_780_000_000_000; // 2026

    fn flushed(h: &ListenHistory) {
        assert!(h.flush(Duration::from_secs(5)));
    }

    #[test]
    fn appends_in_order_and_survive_a_reload() {
        let dir = TempDir::new("history-append");
        let h = ListenHistory::new(dir.to_path_buf(), on);
        for i in 0..20 {
            h.record(local(T0 + i * 1000 * 300, &format!("s{i}")));
        }
        flushed(&h);
        assert_eq!(h.snapshot().len(), 20);
        let again = ListenHistory::new(dir.to_path_buf(), on);
        let titles: Vec<String> = again.snapshot().iter().map(|l| l.title.clone()).collect();
        assert_eq!(titles, (0..20).map(|i| format!("s{i}")).collect::<Vec<_>>());
    }

    #[test]
    fn an_append_before_the_first_read_is_not_counted_twice() {
        let dir = TempDir::new("history-load-order");
        ListenStore::append_to_disk(&dir, &local(T0, "old")).unwrap();
        let h = ListenHistory::new(dir.to_path_buf(), on);
        // The worker loads the file before it appends, so the new line is not loaded on top.
        h.record(local(T0 + 600_000, "new"));
        flushed(&h);
        assert_eq!(h.snapshot().len(), 2);
    }

    #[test]
    fn nothing_is_recorded_while_disabled() {
        let dir = TempDir::new("history-off");
        let h = ListenHistory::new(dir.to_path_buf(), off);
        h.record(local(T0, "a"));
        h.set_pending(Some(local(T0 + 1000, "b")));
        flushed(&h);
        assert!(h.snapshot().is_empty());
        assert!(!dir.join(PENDING_FILE).exists());
        h.set_enabled(true);
        h.record(local(T0, "a"));
        flushed(&h);
        assert_eq!(h.snapshot().len(), 1);
    }

    #[test]
    fn a_pending_listen_is_recovered_once_after_a_crash() {
        let dir = TempDir::new("history-pending");
        {
            let h = ListenHistory::new(dir.to_path_buf(), on);
            h.set_pending(Some(local(T0, "playing")));
            flushed(&h);
            assert!(dir.join(PENDING_FILE).exists());
            // The process dies here: the listen was never finished.
        }
        let h = ListenHistory::new(dir.to_path_buf(), on);
        assert_eq!(h.snapshot().len(), 1, "recovered");
        assert!(!dir.join(PENDING_FILE).exists());
        assert_eq!(ListenHistory::new(dir.to_path_buf(), on).snapshot().len(), 1, "on disk, once");

        // Finished but the checkpoint was not removed yet (died in between): still one listen.
        let h = ListenHistory::new(dir.to_path_buf(), on);
        h.set_pending(Some(local(T0 + 900_000, "next")));
        h.record(local(T0 + 900_000, "next"));
        flushed(&h);
        assert!(!dir.join(PENDING_FILE).exists(), "finishing removes the checkpoint");
        fs::write(dir.join(PENDING_FILE), serde_json::to_vec(&local(T0 + 900_000, "next")).unwrap()).unwrap();
        assert_eq!(ListenHistory::new(dir.to_path_buf(), on).snapshot().len(), 2);
    }

    #[test]
    fn merge_clear_and_epoch() {
        let dir = TempDir::new("history-merge");
        let h = ListenHistory::new(dir.to_path_buf(), on);
        h.record(local(T0, "mine"));
        let mut spotify = local(T0 + 3_600_000, "theirs");
        spotify.src = ListenSource::Spotify;
        spotify.id = None;
        let epoch = h.epoch();
        let r = h.merge(vec![spotify.clone()], epoch).unwrap().unwrap();
        assert_eq!((r.added, r.duplicates), (1, 0));
        let r = h.merge(vec![spotify.clone()], epoch).unwrap().unwrap();
        assert_eq!((r.added, r.duplicates), (0, 1), "re-import is idempotent");
        assert_eq!(ListenHistory::new(dir.to_path_buf(), on).snapshot().len(), 2, "saved");

        h.clear(Some(ListenSource::Spotify)).unwrap();
        assert_eq!(h.snapshot().len(), 1);
        assert!(h.merge(vec![spotify], epoch).unwrap().is_none(), "stale import after a clear");

        let rev = h.revision();
        h.clear(None).unwrap();
        assert!(h.revision() > rev);
        assert!(h.snapshot().is_empty());
        assert!(ListenHistory::new(dir.to_path_buf(), on).snapshot().is_empty());
    }

    #[test]
    fn replace_swaps_the_whole_history() {
        let dir = TempDir::new("history-replace");
        let h = ListenHistory::new(dir.to_path_buf(), on);
        h.record(local(T0, "old"));
        let r = h.replace(vec![local(T0 + 86_400_000 * 400, "restored")]).unwrap();
        assert_eq!(r.added, 1);
        let back = ListenHistory::new(dir.to_path_buf(), on).snapshot();
        assert_eq!(back.iter().map(|l| l.title.as_str()).collect::<Vec<_>>(), ["restored"]);
    }

    #[test]
    fn replace_and_clearing_local_listens_drop_the_checkpoint() {
        let dir = TempDir::new("history-checkpoint");
        let h = ListenHistory::new(dir.to_path_buf(), on);
        h.set_pending(Some(local(T0, "playing")));
        flushed(&h);
        h.replace(vec![local(T0 + 86_400_000, "restored")]).unwrap();
        assert!(!dir.join(PENDING_FILE).exists(), "replace");
        drop(h);
        assert_eq!(ListenHistory::new(dir.to_path_buf(), on).snapshot().len(), 1, "not recovered after a crash");

        let h = ListenHistory::new(dir.to_path_buf(), on);
        h.set_pending(Some(local(T0 + 2 * 86_400_000, "again")));
        flushed(&h);
        h.clear(Some(ListenSource::Spotify)).unwrap();
        assert!(dir.join(PENDING_FILE).exists(), "another source keeps it");
        h.clear(Some(ListenSource::Local)).unwrap();
        assert!(!dir.join(PENDING_FILE).exists(), "clearing local listens");
        assert!(ListenHistory::new(dir.to_path_buf(), on).snapshot().is_empty());
    }

    #[test]
    fn a_failed_write_is_reported_and_not_kept() {
        let dir = TempDir::new("history-readonly");
        let h = ListenHistory::new(dir.to_path_buf(), on);
        assert!(h.snapshot().is_empty());
        // A file where the year file must go makes the write fail.
        fs::create_dir_all(dir.join("2026.jsonl")).unwrap();
        let mut spotify = local(T0, "theirs");
        spotify.src = ListenSource::Spotify;
        assert!(h.merge(vec![spotify], h.epoch()).is_err());
        assert!(h.snapshot().is_empty(), "the merged copy is not swapped in");
    }
}
