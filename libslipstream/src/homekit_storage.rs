use std::sync::Mutex;

use catplay_hap::{HomekitStorageFile, HomekitStorageRef};
use eyre::{Result, eyre};

struct Configured {
    path: String,
    storage: Option<HomekitStorageRef>,
}

/// The Android service can restart without restarting the process. The process
/// retains the same identity and retries a failed load, rather than silently
/// pairing with a new one after an I/O error.
pub(crate) struct HomekitSlot(Mutex<Option<Configured>>);

impl HomekitSlot {
    pub(crate) const fn new() -> Self {
        Self(Mutex::new(None))
    }

    pub(crate) fn init(&self, path: &str) -> Result<()> {
        self.configure(path, load).map(|_| ())
    }

    pub(crate) fn storage(&self) -> Result<HomekitStorageRef> {
        self.get(load)
    }

    fn configure(
        &self,
        path: &str,
        load: impl FnOnce(&str) -> Result<HomekitStorageRef>,
    ) -> Result<HomekitStorageRef> {
        let mut state = self
            .0
            .lock()
            .map_err(|_| eyre!("HomeKit initialization lock poisoned"))?;
        let configured = state.get_or_insert_with(|| Configured {
            path: path.to_owned(),
            storage: None,
        });
        if configured.path != path {
            return Err(eyre!(
                "HomeKit storage cannot change paths while the process is active"
            ));
        }
        configured.get_or_load(load)
    }

    fn get(
        &self,
        load: impl FnOnce(&str) -> Result<HomekitStorageRef>,
    ) -> Result<HomekitStorageRef> {
        match self
            .0
            .lock()
            .map_err(|_| eyre!("HomeKit initialization lock poisoned"))?
            .as_mut()
        {
            Some(configured) => configured.get_or_load(load),
            // Platforms without a configured persistent storage path may use
            // an ephemeral identity. A configured but failed load must not.
            None => Ok(HomekitStorageFile::memory()),
        }
    }
}

impl Configured {
    fn get_or_load(
        &mut self,
        load: impl FnOnce(&str) -> Result<HomekitStorageRef>,
    ) -> Result<HomekitStorageRef> {
        if let Some(storage) = &self.storage {
            return Ok(storage.clone());
        }
        let storage = load(&self.path)?;
        self.storage = Some(storage.clone());
        Ok(storage)
    }
}

fn load(path: &str) -> Result<HomekitStorageRef> {
    let storage = HomekitStorageFile::file(path).map_err(|e| eyre!("{e:?}"))?;
    tracing::info!(
        "HomeKit identity {} from {path} ({} accessory pairing(s) known)",
        storage.device_id(),
        storage.paired_ids().len()
    );
    Ok(storage)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;

    #[test]
    fn repeat_initialization_does_not_reload_or_replace_identity() {
        let slot = HomekitSlot::new();
        let first = slot
            .configure("homekit.bin", |_| Ok(HomekitStorageFile::memory()))
            .unwrap();
        let again = slot
            .configure("homekit.bin", |_| panic!("already initialized"))
            .unwrap();
        assert!(Arc::ptr_eq(&first, &again));
        assert!(
            slot.configure("another.bin", |_| panic!("different path"))
                .is_err()
        );
        assert!(Arc::ptr_eq(
            &first,
            &slot.get(|_| panic!("already initialized")).unwrap()
        ));
    }

    #[test]
    fn persistent_load_failure_retries_same_path_without_ephemeral_fallback() {
        let slot = HomekitSlot::new();
        assert!(
            slot.configure("homekit.bin", |_| Err(eyre!("I/O unavailable")))
                .is_err()
        );
        assert!(
            slot.get(|path| {
                assert_eq!(path, "homekit.bin");
                Err(eyre!("still unavailable"))
            })
            .is_err()
        );
        let loaded = slot
            .get(|path| {
                assert_eq!(path, "homekit.bin");
                Ok(HomekitStorageFile::memory())
            })
            .unwrap();
        assert!(Arc::ptr_eq(
            &loaded,
            &slot.get(|_| panic!("already initialized")).unwrap()
        ));
    }
    #[test]
    fn actual_file_load_retries_and_same_process_restart_retains_identity() {
        let dir =
            std::env::temp_dir().join(format!("slipstream-homekit-slot-{}", uuid::Uuid::new_v4()));
        let path = dir.join("homekit.bin");
        let path = path.to_str().unwrap();
        let slot = HomekitSlot::new();
        assert!(slot.init(path).is_err());
        std::fs::create_dir(&dir).unwrap();
        let first = slot.storage().unwrap();
        let saved = std::fs::read(path).unwrap();
        slot.init(path).unwrap();
        assert!(Arc::ptr_eq(&first, &slot.storage().unwrap()));
        assert_eq!(std::fs::read(path).unwrap(), saved);
        std::fs::remove_dir_all(&dir).unwrap();
    }
    #[test]
    fn concurrent_initialization_uses_one_loader() {
        use std::sync::{
            Barrier,
            atomic::{AtomicUsize, Ordering},
        };
        let slot = Arc::new(HomekitSlot::new());
        let ready = Arc::new(Barrier::new(4));
        let loads = Arc::new(AtomicUsize::new(0));
        let threads: Vec<_> = (0..4)
            .map(|_| {
                let slot = slot.clone();
                let ready = ready.clone();
                let loads = loads.clone();
                std::thread::spawn(move || {
                    ready.wait();
                    slot.configure("homekit.bin", |_| {
                        loads.fetch_add(1, Ordering::SeqCst);
                        Ok(HomekitStorageFile::memory())
                    })
                    .unwrap()
                })
            })
            .collect();
        let identities: Vec<_> = threads.into_iter().map(|t| t.join().unwrap()).collect();
        assert_eq!(loads.load(Ordering::SeqCst), 1);
        assert!(identities.iter().all(|id| Arc::ptr_eq(id, &identities[0])));
    }
}
