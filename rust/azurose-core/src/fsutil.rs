//! Small filesystem helpers shared by the stores: a wall clock in ms, crash-safe writes and
//! JSON loading with one-generation backup recovery.

use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;

/// Unix time in milliseconds (0 if the clock is before the epoch).
pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

static TMP_SEQ: AtomicU64 = AtomicU64::new(0);

/// A fresh sibling path of `dest` for staging a write: unique per process, thread and call, and it
/// keeps `dest`'s extension (format sniffers such as lofty look at it). Same directory means the
/// final `rename` never crosses a filesystem.
pub fn unique_sibling(dest: &Path) -> PathBuf {
    let seq = TMP_SEQ.fetch_add(1, Ordering::Relaxed);
    let name = dest.file_name().and_then(|n| n.to_str()).unwrap_or("file");
    let tmp_name = match dest.extension().and_then(|e| e.to_str()) {
        Some(ext) => format!(".{name}.{}-{seq}.tmp.{ext}", std::process::id()),
        None => format!(".{name}.{}-{seq}.tmp", std::process::id()),
    };
    dest.with_file_name(tmp_name)
}

/// Writes `bytes` to a sibling temp file and renames it over `dest`, so readers see either the old
/// or the new file (never a truncated one) even if the process dies or two writers race.
pub fn write_atomic(dest: &Path, bytes: &[u8]) -> io::Result<()> {
    let tmp = unique_sibling(dest);
    if let Err(e) = fs::write(&tmp, bytes) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    if let Err(e) = fs::rename(&tmp, dest) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    Ok(())
}

/// Atomic JSON persistence with a one-generation backup, the shape every store in this crate uses:
/// `bytes` go to a temp file, the current file (if any) becomes `backup`, then the temp file
/// replaces it. Callers hold their own write lock.
pub fn save_with_backup(path: &Path, backup: &Path, bytes: &[u8]) -> io::Result<()> {
    let tmp = unique_sibling(path);
    if let Err(e) = fs::write(&tmp, bytes) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    if path.exists() {
        keep_as_backup(path, backup);
    }
    if let Err(e) = fs::rename(&tmp, path) {
        let _ = fs::remove_file(&tmp);
        return Err(e);
    }
    Ok(())
}

/// Makes `bak` hold the current `path` before `path` is replaced by a rename.
///
/// A hard link costs nothing, where a copy rewrote the whole file (a large `library.json`) on
/// every save. The rename that follows gives `path` a new inode, so the two only share one for
/// that moment and a later in-place edit of `path` never reaches `bak`. File systems without
/// hard links fall back to the copy.
///
/// Never writes into an existing `bak`: if an earlier rename failed it may still be a link to
/// `path`, and copying onto it would truncate the primary. When it can't be removed, the old
/// backup is kept.
fn keep_as_backup(path: &Path, bak: &Path) {
    match fs::remove_file(bak) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(_) => return,
    }
    if fs::hard_link(path, bak).is_err() && !bak.exists() {
        let _ = fs::copy(path, bak);
    }
}

/// What [`load_json_with_backup`] found.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum JsonLoad<T> {
    /// The primary file was present and parsed.
    Loaded(T),
    /// The primary was missing or damaged, the backup parsed, and it was copied back as the
    /// live file (also when the primary was missing, not just corrupt).
    Restored(T),
    /// Neither file exists.
    Missing,
    /// The primary exists but did not parse, and the backup is missing or unreadable.
    Corrupt,
}

/// Reads `path`, falling back to `backup` when it is missing or unreadable. A corrupt primary is
/// copied to `corrupt` for diagnosis, and a usable backup is copied back to `path` so the live
/// file is valid again. Callers that write the file hold their own write lock.
pub(crate) fn load_json_with_backup<T: DeserializeOwned>(
    path: &Path,
    backup: &Path,
    corrupt: &Path,
) -> JsonLoad<T> {
    load_with_backup(path, backup, corrupt, |bytes| {
        serde_json::from_slice(bytes).ok()
    })
}

/// [`load_json_with_backup`] serialized with `write_lock` whenever recovery is needed: fast-paths
/// a valid primary file without taking the lock, and re-reads under `write_lock` before restoring
/// `.bak` atomically so a concurrent writer's fresh save can never be clobbered.
pub(crate) fn load_json_with_backup_locked<T: DeserializeOwned>(
    path: &Path,
    backup: &Path,
    corrupt: &Path,
    write_lock: &Mutex<()>,
) -> JsonLoad<T> {
    load_with_backup_locked(path, backup, corrupt, write_lock, |bytes| {
        serde_json::from_slice(bytes).ok()
    })
}

/// [`load_with_backup`] serialized with `write_lock` whenever recovery is needed.
pub(crate) fn load_with_backup_locked<T>(
    path: &Path,
    backup: &Path,
    corrupt: &Path,
    write_lock: &Mutex<()>,
    parse: impl Fn(&[u8]) -> Option<T>,
) -> JsonLoad<T> {
    if let Ok(bytes) = fs::read(path)
        && let Some(value) = parse(&bytes)
    {
        return JsonLoad::Loaded(value);
    }
    let _guard = write_lock.lock().unwrap_or_else(|p| p.into_inner());
    load_with_backup(path, backup, corrupt, parse)
}

/// [`load_json_with_backup`] with a custom parser (settings use a lenient parser).
/// Callers must already hold the store's write lock when recovery might write to `path`.
pub(crate) fn load_with_backup<T>(
    path: &Path,
    backup: &Path,
    corrupt: &Path,
    parse: impl Fn(&[u8]) -> Option<T>,
) -> JsonLoad<T> {
    let primary_exists = path.exists();
    if primary_exists {
        if let Ok(bytes) = fs::read(path)
            && let Some(value) = parse(&bytes)
        {
            return JsonLoad::Loaded(value);
        }
        let _ = fs::copy(path, corrupt);
    }
    if backup.exists()
        && let Ok(bytes) = fs::read(backup)
        && let Some(value) = parse(&bytes)
    {
        let _ = write_atomic(path, &bytes);
        return JsonLoad::Restored(value);
    }
    if primary_exists {
        JsonLoad::Corrupt
    } else {
        JsonLoad::Missing
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "rusty-fsutil-{name}-{}",
            std::process::id()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn unique_sibling_keeps_extension_and_differs_per_call() {
        let a = unique_sibling(Path::new("/x/y/song.flac"));
        let b = unique_sibling(Path::new("/x/y/song.flac"));
        assert_ne!(a, b);
        assert_eq!(a.parent(), Some(Path::new("/x/y")));
        assert_eq!(a.extension().and_then(|e| e.to_str()), Some("flac"));
        let plain = unique_sibling(Path::new("/x/y/noext"));
        assert!(plain.to_string_lossy().ends_with(".tmp"));
    }

    #[test]
    fn write_atomic_replaces_and_leaves_no_temp_files() {
        let dir = temp_dir("atomic");
        let dest = dir.join("a.json");
        write_atomic(&dest, b"one").unwrap();
        write_atomic(&dest, b"two").unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"two");
        save_with_backup(&dest, &dir.join("a.json.bak"), b"three").unwrap();
        assert_eq!(fs::read(&dest).unwrap(), b"three");
        assert_eq!(fs::read(dir.join("a.json.bak")).unwrap(), b"two");
        assert_eq!(fs::read_dir(&dir).unwrap().count(), 2, "only the two real files remain");
        // A write into a missing directory fails and cleans up after itself.
        assert!(write_atomic(&dir.join("missing/x"), b"z").is_err());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn backup_is_a_hard_link_that_a_later_in_place_edit_cannot_reach() {
        let dir = temp_dir("hardlink");
        let path = dir.join("data.json");
        let bak = dir.join("data.json.bak");
        save_with_backup(&path, &bak, b"one").unwrap();
        assert!(!bak.exists(), "nothing to back up on the first save");
        save_with_backup(&path, &bak, b"two").unwrap();
        assert_eq!(fs::read(&path).unwrap(), b"two");
        assert_eq!(fs::read(&bak).unwrap(), b"one");

        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            let live = fs::metadata(&path).unwrap();
            let backup = fs::metadata(&bak).unwrap();
            assert_ne!(live.ino(), backup.ino(), "the backup is the previous inode");
        }

        // Editing the live file in place (an editor, a crash mid-write) leaves the backup alone.
        fs::write(&path, b"garbage").unwrap();
        assert_eq!(fs::read(&bak).unwrap(), b"one");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn load_recovers_from_the_backup_when_the_primary_is_missing_or_corrupt() {
        let dir = temp_dir("recover");
        let path = dir.join("data.json");
        let bak = dir.join("data.json.bak");
        let corrupt = dir.join("data.json.corrupt");
        fs::write(&bak, br#"{"value":7}"#).unwrap();

        // Missing primary (not just a damaged one): the backup is restored as the live file.
        match load_json_with_backup::<Value>(&path, &bak, &corrupt) {
            JsonLoad::Restored(v) => assert_eq!(v["value"], 7),
            _ => panic!("missing primary must recover from the backup"),
        }
        assert_eq!(fs::read(&path).unwrap(), br#"{"value":7}"#);

        // Corrupt primary: kept aside, backup wins.
        fs::write(&path, b"{oops").unwrap();
        match load_json_with_backup::<Value>(&path, &bak, &corrupt) {
            JsonLoad::Restored(v) => assert_eq!(v["value"], 7),
            _ => panic!("corrupt primary must recover from the backup"),
        }
        assert_eq!(fs::read(&corrupt).unwrap(), b"{oops");
        assert_eq!(fs::read(&path).unwrap(), br#"{"value":7}"#);

        // No backup and nothing parseable.
        fs::remove_file(&bak).unwrap();
        fs::write(&path, b"{oops").unwrap();
        assert_eq!(load_json_with_backup::<Value>(&path, &bak, &corrupt), JsonLoad::Corrupt);
        fs::remove_file(&path).unwrap();
        assert_eq!(load_json_with_backup::<Value>(&path, &bak, &corrupt), JsonLoad::Missing);
        let _ = fs::remove_dir_all(&dir);
    }
}
