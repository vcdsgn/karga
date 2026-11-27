//! Linux private-file capabilities: no path-based reopen after directory validation.
use super::{Error, Result};
use rustix::fs::{self, AtFlags, FileType, FlockOperation, Mode, OFlags};
use std::{
    fs::File,
    io::{Read, Write},
    path::{Component, Path},
};
use zeroize::Zeroizing;
const LIMIT: u64 = 65536;
pub(super) struct Directory(File);
impl Directory {
    pub fn open(path: &Path) -> Result<Self> {
        if !path.is_absolute() || path.components().any(|c| matches!(c, Component::ParentDir)) {
            return Err(Error::UnsafePath);
        }
        let mut fd: File = fs::open(
            "/",
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(|_| Error::Io)?
        .into();
        let mut count = 0;
        for c in path.components() {
            let Component::Normal(name) = c else { continue };
            count += 1;
            let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
            let next = match fs::openat(&fd, name, flags, Mode::empty()) {
                Ok(v) => v,
                Err(rustix::io::Errno::NOENT) => {
                    match fs::mkdirat(&fd, name, Mode::from_raw_mode(0o700)) {
                        Ok(()) => fd.sync_all().map_err(|_| Error::Io)?,
                        Err(rustix::io::Errno::EXIST) => {}
                        Err(_) => return Err(Error::Io),
                    }
                    fs::openat(&fd, name, flags, Mode::empty()).map_err(|_| Error::UnsafePath)?
                }
                Err(_) => return Err(Error::UnsafePath),
            };
            let st = fs::fstat(&next).map_err(|_| Error::Io)?;
            let uid = rustix::process::geteuid().as_raw();
            // Root-owned sticky /tmp is allowed as an ancestor, never as the private leaf.
            let sticky_root = st.st_uid == 0 && st.st_mode & 0o1000 != 0;
            // User-owned ancestors may be group-writable (common XDG defaults). Never repair
            // unrelated directories; the final Karga directory must be private and owned.
            if st.st_uid != uid && st.st_uid != 0
                || (st.st_mode & 0o002 != 0 && !sticky_root)
                || (st.st_uid != uid && st.st_mode & 0o020 != 0 && !sticky_root)
            {
                return Err(Error::UnsafePath);
            }
            fd = next.into();
        }
        let st = fs::fstat(&fd).map_err(|_| Error::Io)?;
        if count == 0
            || st.st_uid != rustix::process::geteuid().as_raw()
            || st.st_mode & 0o7777 != 0o700
        {
            return Err(Error::Permissions);
        }
        Ok(Self(fd))
    }
    fn checked(&self, name: &str, flags: OFlags, create: bool) -> Result<Option<File>> {
        let flags = flags | OFlags::NOFOLLOW | OFlags::CLOEXEC | OFlags::NONBLOCK;
        let flags = if create {
            flags | OFlags::CREATE
        } else {
            flags
        };
        let fd = match fs::openat(&self.0, name, flags, Mode::from_raw_mode(0o600)) {
            Ok(fd) => fd,
            Err(rustix::io::Errno::NOENT) if !create => return Ok(None),
            Err(_) => return Err(Error::UnsafeFile),
        };
        let st = fs::fstat(&fd).map_err(|_| Error::Io)?;
        if FileType::from_raw_mode(st.st_mode) != FileType::RegularFile
            || st.st_uid != rustix::process::geteuid().as_raw()
            || st.st_mode & 0o7777 != 0o600
            || st.st_nlink != 1
        {
            return Err(Error::Permissions);
        }
        if st.st_size < 0 || st.st_size as u64 > LIMIT {
            return Err(Error::TooLarge);
        }
        Ok(Some(fd.into()))
    }
    pub fn lock(&self, name: &str) -> Result<File> {
        let file = self.checked(name, OFlags::RDWR, true)?.ok_or(Error::Io)?;
        fs::flock(&file, FlockOperation::NonBlockingLockExclusive).map_err(|_| Error::Busy)?;
        Ok(file)
    }
    pub fn read(&self, name: &str) -> Result<Option<Zeroizing<Vec<u8>>>> {
        let Some(file) = self.checked(name, OFlags::RDONLY, false)? else {
            return Ok(None);
        };
        let mut data = Zeroizing::new(Vec::new());
        file.take(LIMIT + 1)
            .read_to_end(&mut data)
            .map_err(|_| Error::Io)?;
        if data.len() as u64 > LIMIT {
            return Err(Error::TooLarge);
        }
        Ok(Some(data))
    }
    pub fn remove(&self, name: &str) -> Result<()> {
        if self.checked(name, OFlags::RDONLY, false)?.is_some() {
            fs::unlinkat(&self.0, name, AtFlags::empty()).map_err(|_| Error::Io)?;
            self.0.sync_all().map_err(|_| Error::Io)?;
        }
        Ok(())
    }
    pub fn write(&self, name: &str, data: &[u8]) -> Result<()> {
        self.replace(name, data, || Ok(()))
    }
    fn replace(
        &self,
        name: &str,
        data: &[u8],
        before_rename: impl FnOnce() -> Result<()>,
    ) -> Result<()> {
        if data.len() as u64 > LIMIT {
            return Err(Error::TooLarge);
        }
        self.checked(name, OFlags::RDONLY, false)?;
        let temp = format!(".write-{}", super::new_revision()?);
        let fd = fs::openat(
            &self.0,
            temp.as_str(),
            OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::from_raw_mode(0o600),
        )
        .map_err(|_| Error::Io)?;
        let mut file: File = fd.into();
        // Capability-held cleanup also runs on error and unwind, without following paths.
        struct Pending<'a> {
            dir: &'a Directory,
            name: String,
        }
        impl Drop for Pending<'_> {
            fn drop(&mut self) {
                let _ = fs::unlinkat(&self.dir.0, self.name.as_str(), AtFlags::empty());
            }
        }
        let pending = Pending {
            dir: self,
            name: temp,
        };
        // This exclusive-created file is ours; restrictive umasks must not produce an unreadable commit.
        fs::fchmod(&file, Mode::from_raw_mode(0o600)).map_err(|_| Error::Io)?;
        file.write_all(data).map_err(|_| Error::Io)?;
        file.sync_all().map_err(|_| Error::Io)?;
        before_rename()?;
        fs::renameat(&self.0, pending.name.as_str(), &self.0, name).map_err(|_| Error::Io)?;
        self.0.sync_all().map_err(|_| Error::Durability)?;
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        fs as stdfs,
        os::unix::fs::{symlink, PermissionsExt},
    };
    fn root() -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!(
            "karga-fs-{}",
            super::super::new_revision().unwrap()
        ));
        stdfs::create_dir(&p).unwrap();
        stdfs::set_permissions(&p, stdfs::Permissions::from_mode(0o700)).unwrap();
        p
    }
    #[test]
    fn interrupted_write_preserves_old_and_cleans_temp() {
        let p = root();
        let d = Directory::open(&p).unwrap();
        d.write("draft.json", b"old").unwrap();
        assert_eq!(
            d.replace("draft.json", b"new", || Err(Error::Io)),
            Err(Error::Io)
        );
        assert_eq!(d.read("draft.json").unwrap().unwrap().as_slice(), b"old");
        assert_eq!(stdfs::read_dir(&p).unwrap().count(), 1);
        stdfs::remove_dir_all(p).unwrap();
    }
    #[test]
    fn symlink_ancestor_leaf_and_target_are_rejected() {
        let p = root();
        let real = p.join("real");
        stdfs::create_dir(&real).unwrap();
        stdfs::set_permissions(&real, stdfs::Permissions::from_mode(0o700)).unwrap();
        symlink(&real, p.join("link")).unwrap();
        assert!(Directory::open(&p.join("link/child")).is_err());
        assert!(!real.join("child").exists());
        let d = Directory::open(&real).unwrap();
        let target = p.join("victim");
        stdfs::write(&target, b"untouched").unwrap();
        symlink(&target, real.join("draft.json")).unwrap();
        assert!(d.write("draft.json", b"bad").is_err());
        assert!(d.read("draft.json").is_err());
        assert_eq!(stdfs::read(target).unwrap(), b"untouched");
        stdfs::remove_dir_all(p).unwrap();
    }
    #[test]
    fn permissive_leaf_hardlink_and_oversize_are_rejected() {
        let p = root();
        stdfs::set_permissions(&p, stdfs::Permissions::from_mode(0o755)).unwrap();
        assert!(matches!(Directory::open(&p), Err(Error::Permissions)));
        stdfs::set_permissions(&p, stdfs::Permissions::from_mode(0o700)).unwrap();
        let d = Directory::open(&p).unwrap();
        d.write("a", b"a").unwrap();
        stdfs::hard_link(p.join("a"), p.join("b")).unwrap();
        assert!(d.read("a").is_err());
        assert!(d.write("a", b"b").is_err());
        assert_eq!(
            d.write("large", &vec![0; LIMIT as usize + 1]),
            Err(Error::TooLarge)
        );
        stdfs::remove_dir_all(p).unwrap();
    }
    #[test]
    fn renamed_directory_stays_pinned_and_replacement_symlink_is_not_followed() {
        let p = root();
        let original = p.join("original");
        let kept = p.join("kept");
        let victim = p.join("victim");
        stdfs::create_dir(&victim).unwrap();
        let d = Directory::open(&original).unwrap();
        stdfs::rename(&original, &kept).unwrap();
        symlink(&victim, &original).unwrap();
        d.write("data", b"private").unwrap();
        assert_eq!(stdfs::read(kept.join("data")).unwrap(), b"private");
        assert!(!victim.join("data").exists());
        stdfs::remove_dir_all(p).unwrap();
    }
    #[test]
    fn fifo_is_refused_without_waiting_for_a_writer() {
        let p = root();
        let d = Directory::open(&p).unwrap();
        fs::mknodat(&d.0, "pipe", FileType::Fifo, Mode::from_raw_mode(0o600), 0).unwrap();
        assert!(matches!(d.read("pipe"), Err(Error::Permissions)));
        stdfs::remove_dir_all(p).unwrap();
    }
    /// A lock released by drop can stay held briefly while a child process forked by a parallel test still
    /// holds the descriptor. Busy is retried for a few seconds; a lock that never releases still fails.
    fn lock_released(d: &Directory) -> bool {
        let started = std::time::Instant::now();
        loop {
            match d.lock("lock") {
                Ok(_) => return true,
                Err(Error::Busy) if started.elapsed() < std::time::Duration::from_secs(5) => {
                    std::thread::sleep(std::time::Duration::from_millis(20));
                }
                Err(_) => return false,
            }
        }
    }
    #[test]
    fn private_files_and_nonblocking_lock() {
        let p = root();
        let d = Directory::open(&p).unwrap();
        let lock = d.lock("lock").unwrap();
        assert!(matches!(d.lock("lock"), Err(Error::Busy)));
        drop(lock);
        assert!(lock_released(&d));
        d.write("data", b"private").unwrap();
        assert_eq!(
            stdfs::metadata(p.join("data"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        stdfs::remove_dir_all(p).unwrap();
    }
}
