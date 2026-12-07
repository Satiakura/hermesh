//! Moving files to the user's trash instead of deleting them, so a removed skill can be put
//! back (docs/desktop/customize-design.md §9.2).

use std::io;
use std::path::Path;
use std::path::PathBuf;

/// Where removed files go.
#[derive(Clone, Debug)]
pub struct Trash {
    files: PathBuf,
    /// The freedesktop layout keeps a `.trashinfo` file for each removed item.
    info: Option<PathBuf>,
    /// Windows' Recycle Bin, which the shell fills: it is no folder to move files into.
    #[cfg_attr(not(windows), allow(dead_code, reason = "read on Windows only"))]
    recycle_bin: bool,
}

impl Trash {
    /// The user's trash: `~/.Trash` on macOS, the Recycle Bin on Windows, the freedesktop trash
    /// elsewhere.
    pub fn system() -> io::Result<Self> {
        if cfg!(windows) {
            return Ok(Self { files: PathBuf::new(), info: None, recycle_bin: true });
        }
        let home = std::env::home_dir().ok_or_else(|| io::Error::new(io::ErrorKind::NotFound, "no home directory"))?;
        if cfg!(target_os = "macos") {
            return Ok(Self { files: home.join(".Trash"), info: None, recycle_bin: false });
        }
        let data = std::env::var_os("XDG_DATA_HOME").map(PathBuf::from).unwrap_or_else(|| home.join(".local/share"));
        let root = data.join("Trash");
        Ok(Self { files: root.join("files"), info: Some(root.join("info")), recycle_bin: false })
    }

    /// A trash in a directory of one's own (tests).
    pub fn at(dir: &Path) -> Self {
        Self { files: dir.join("files"), info: None, recycle_bin: false }
    }

    /// Moves `path` into the trash under a name not taken yet, and returns where it went (the
    /// path itself for the Recycle Bin, which names no place).
    pub fn put(&self, path: &Path) -> io::Result<PathBuf> {
        #[cfg(windows)]
        if self.recycle_bin {
            recycle(path)?;
            return Ok(path.to_path_buf());
        }
        std::fs::create_dir_all(&self.files)?;
        let name = path.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_else(|| "item".into());
        let mut target = self.files.join(&name);
        let mut n = 2;
        while target.exists() || target.symlink_metadata().is_ok() {
            target = self.files.join(format!("{name} {n}"));
            n += 1;
        }
        her_tools::files::rename(path, &target)?;
        if let Some(info) = &self.info {
            std::fs::create_dir_all(info)?;
            let file_name = target.file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or_default();
            let date = chrono::Local::now().format("%Y-%m-%dT%H:%M:%S");
            let original = dunce::canonicalize(path.parent().unwrap_or(Path::new("/")))
                .unwrap_or_else(|_| path.parent().unwrap_or(Path::new("/")).to_path_buf())
                .join(&name);
            std::fs::write(
                info.join(format!("{file_name}.trashinfo")),
                format!("[Trash Info]\nPath={}\nDeletionDate={date}\n", original.display()),
            )?;
        }
        Ok(target)
    }

    /// Trashes an already quarantined POSIX directory without replacing any
    /// existing item. A failed move leaves the quarantined tree where it was.
    #[cfg(unix)]
    pub(crate) fn put_reviewed(&self, backup: &Path, original: &Path) -> io::Result<()> {
        use std::io::Write;
        use std::os::unix::ffi::OsStrExt;

        std::fs::create_dir_all(&self.files)?;
        if let Some(info) = &self.info {
            std::fs::create_dir_all(info)?;
        }
        let original_name = original.file_name().and_then(|s| s.to_str()).ok_or_else(|| io::Error::other("no original name"))?;
        let mut encoded = String::new();
        for &byte in original.as_os_str().as_bytes() {
            if byte.is_ascii_alphanumeric() || b"/-._~".contains(&byte) {
                encoded.push(byte as char);
            } else {
                use std::fmt::Write as _;
                write!(encoded, "%{byte:02X}").expect("writing to String");
            }
        }
        let date = chrono::Local::now().format("%Y-%m-%dT%H:%M:%S");
        for index in 1..=10_000 {
            let name = if index == 1 { original_name.to_owned() } else { format!("{original_name} {index}") };
            let target = self.files.join(&name);
            let info = self.info.as_ref().map(|info| info.join(format!("{name}.trashinfo")));
            if let Some(path) = &info {
                match std::fs::OpenOptions::new().write(true).create_new(true).open(path) {
                    Ok(mut file) => {
                        if let Err(err) = writeln!(file, "[Trash Info]\nPath={encoded}\nDeletionDate={date}") {
                            let _ = std::fs::remove_file(path);
                            return Err(err);
                        }
                    }
                    Err(err) if err.kind() == io::ErrorKind::AlreadyExists => continue,
                    Err(err) => return Err(err),
                }
            }
            match her_tools::files::rename_noreplace(backup, &target) {
                Ok(()) => return Ok(()),
                Err(err) => {
                    if let Some(path) = &info {
                        let _ = std::fs::remove_file(path);
                    }
                    if err.kind() != io::ErrorKind::AlreadyExists {
                        return Err(err);
                    }
                }
            }
        }
        Err(io::Error::other("no free name in the Trash"))
    }
}

/// Sends `path` to the Recycle Bin, as Explorer's Delete does, asking and showing nothing.
#[cfg(windows)]
fn recycle(path: &Path) -> io::Result<()> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::UI::Shell::FO_DELETE;
    use windows_sys::Win32::UI::Shell::FOF_ALLOWUNDO;
    use windows_sys::Win32::UI::Shell::FOF_NOCONFIRMATION;
    use windows_sys::Win32::UI::Shell::FOF_NOERRORUI;
    use windows_sys::Win32::UI::Shell::FOF_SILENT;
    use windows_sys::Win32::UI::Shell::SHFILEOPSTRUCTW;
    use windows_sys::Win32::UI::Shell::SHFileOperationW;

    // The shell takes a list of full paths, each ended by a NUL and the list by one more.
    let from: Vec<u16> = std::path::absolute(path)?.as_os_str().encode_wide().chain([0, 0]).collect();
    // SAFETY: zeroes are a valid value of this plain C struct.
    let mut operation: SHFILEOPSTRUCTW = unsafe { std::mem::zeroed() };
    operation.wFunc = FO_DELETE;
    operation.pFrom = from.as_ptr();
    operation.fFlags = (FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_NOERRORUI | FOF_SILENT) as u16;
    // SAFETY: `operation` is filled in as the call takes it, and `from` outlives the call.
    let status = unsafe { SHFileOperationW(&mut operation) };
    if status != 0 || operation.fAnyOperationsAborted != 0 {
        return Err(io::Error::other(format!("the Recycle Bin did not take {} (code {status:#x})", path.display())));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_never_collide() {
        let dir = tempfile::tempdir().unwrap();
        let trash = Trash::at(&dir.path().join("trash"));
        for _ in 0..2 {
            let item = dir.path().join("lint");
            std::fs::create_dir_all(&item).unwrap();
            std::fs::write(item.join("SKILL.md"), "x").unwrap();
            trash.put(&item).unwrap();
            assert!(!item.exists());
        }
        assert!(dir.path().join("trash/files/lint/SKILL.md").exists());
        assert!(dir.path().join("trash/files/lint 2/SKILL.md").exists());
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn reviewed_trash_stores_the_original_path() {
        let dir = tempfile::tempdir().unwrap();
        let original = dir.path().join("user skills/lint");
        let backup = dir.path().join(".skill-recovery-fixture/lint");
        std::fs::create_dir_all(&backup).unwrap();
        std::fs::write(backup.join("SKILL.md"), "reviewed previous version").unwrap();
        let mut trash = Trash::at(&dir.path().join("trash"));
        trash.info = Some(dir.path().join("trash/info"));
        std::fs::create_dir_all(trash.files.join("lint")).unwrap();

        trash.put_reviewed(&backup, &original).unwrap();
        assert!(!backup.exists());
        assert!(trash.files.join("lint").is_dir());
        assert_eq!(std::fs::read_to_string(trash.files.join("lint 2/SKILL.md")).unwrap(), "reviewed previous version");
        let info = std::fs::read_to_string(trash.info.unwrap().join("lint 2.trashinfo")).unwrap();
        assert!(info.lines().any(|line| line.ends_with("/user%20skills/lint") && line.starts_with("Path=")));
    }
}

/// The Recycle Bin takes a folder, which is then gone from where it was.
#[cfg(all(test, windows))]
mod windows_tests {
    use super::*;

    #[test]
    fn the_recycle_bin_takes_a_folder() {
        let dir = tempfile::tempdir().unwrap();
        let item = dir.path().join("lint 技能");
        std::fs::create_dir_all(&item).unwrap();
        std::fs::write(item.join("SKILL.md"), "x").unwrap();
        Trash::system().unwrap().put(&item).unwrap();
        assert!(!item.exists());
    }
}
