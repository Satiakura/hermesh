//! Guarded installation of an archive received by this Her console.

use std::fs;
use std::fs::File;
use std::io::{self, Read, Seek, Write};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use her_protocol::api::{SkillScope, SkillState};
use her_protocol::customize::{
    SkillInstallDecision, SkillSource, SkillSourceKind, SkillsCommitInstallArchiveParams, SkillsCommitInstallArchiveResult,
    SkillsPrepareInstallArchiveParams, SkillsPrepareInstallArchiveResult,
};
use her_tools::files::{is_reparse_point, open_regular_nofollow, rename_noreplace};
use ring::{digest, hmac};

use super::{
    InstallError, MAX_DEPTH, MAX_FILES, MAX_TOTAL_BYTES, SKILL_FILE, SOURCE_FILE, collect, copy_into, find_skill_dir, folder_name, io_err,
    read_entry, unpack_from,
};
use crate::config_edit;
use crate::paths::HerHome;

const MAX_ARCHIVE_BYTES: u64 = 50 << 20;

pub fn prepare(home: &HerHome, req: &SkillsPrepareInstallArchiveParams) -> Result<SkillsPrepareInstallArchiveResult, InstallError> {
    let plan = extract(home, &req.from, &req.archive_sha256)?;
    let current = fingerprint(&plan.target)?;
    let review_token = token(&plan, current.as_ref());
    let conflict = current.is_some().then(|| plan.target.clone());
    Ok(SkillsPrepareInstallArchiveResult {
        skill: plan.skill,
        target: plan.target,
        conflict,
        review_token,
    })
}

pub fn commit(home: &HerHome, req: &SkillsCommitInstallArchiveParams) -> Result<SkillsCommitInstallArchiveResult, InstallError> {
    if !is_sha256(&req.review_token) {
        return invalid("a valid archive review token is required");
    }
    let plan = extract(home, &req.from, &req.archive_sha256)?;
    let _lock = write_lock(&plan.root)?;
    let current = fingerprint(&plan.target)?;
    if token(&plan, current.as_ref()) != req.review_token || current.is_some() != (req.decision == SkillInstallDecision::Replace) {
        return Err(conflict(&plan));
    }

    let staged = plan.scratch.path().join("ready");
    let files = collect(&plan.source_dir)?;
    let installed_digest = copy_into(&plan.source_dir, &files, &staged)?;
    let source = SkillSource {
        kind: SkillSourceKind::Upload,
        id: None,
        version: None,
        sha256: Some(installed_digest),
        installed_at: Some(chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Secs, true)),
    };
    let mut record = serde_json::to_vec_pretty(&source).map_err(|e| io_err("cannot record the skill source")(io::Error::other(e)))?;
    record.push(b'\n');
    fs::write(staged.join(SOURCE_FILE), record).map_err(io_err("cannot record the skill source"))?;
    let staged_proof = fingerprint(&staged)?.ok_or_else(|| InstallError::Invalid("the staged skill disappeared".into()))?;

    let replaced = current.is_some();
    if let Some(expected) = current {
        replace_checked(&plan, &staged, &expected, &staged_proof)?;
    } else {
        promote(&plan, &staged)?;
        if fingerprint(&plan.target)?.as_ref() != Some(&staged_proof) {
            return invalid("could not confirm the installed skill");
        }
    }
    let mut skill = read_entry(plan.target.join(SKILL_FILE), SkillScope::User);
    if skill.state == SkillState::Invalid
        || skill.name != plan.skill.name
        || skill.description != plan.skill.description
        || super::read_source(&plan.target).as_ref() != Some(&source)
    {
        return invalid("could not confirm the installed skill");
    }
    skill.removable = true;
    skill.source = Some(source);
    Ok(SkillsCommitInstallArchiveResult {
        skill,
        target: plan.target,
        replaced,
    })
}

struct Plan {
    scratch: tempfile::TempDir,
    root: PathBuf,
    source_dir: PathBuf,
    archive: PathBuf,
    archive_hash: String,
    skill: her_protocol::api::SkillEntry,
    target: PathBuf,
}

fn extract(home: &HerHome, from: &Path, hash: &str) -> Result<Plan, InstallError> {
    if !is_sha256(hash) {
        return invalid("the exact archive SHA-256 is required");
    }
    let home_path = dunce::canonicalize(home.root()).map_err(io_err("cannot open Her's data directory"))?;
    let staged = home_path.join("uploads").join("console");
    if !from.is_absolute()
        || !staged.is_dir()
        || dunce::canonicalize(&staged).ok().as_ref() != Some(&staged)
        || from.parent().and_then(|parent| dunce::canonicalize(parent).ok()).as_ref() != Some(&staged)
    {
        return invalid("the archive must come from this Her console's private staging directory");
    }
    let Some(name) = from.file_name().and_then(|name| name.to_str()) else {
        return invalid("the staged archive has no valid file name");
    };
    let suffix = name.to_ascii_lowercase();
    if !name
        .split_once('-')
        .is_some_and(|(prefix, rest)| prefix.len() == 16 && lower_hex(prefix) && !rest.is_empty())
        || !(suffix.ends_with(".zip") || suffix.ends_with(".skill"))
    {
        return invalid("choose a staged .zip or .skill archive");
    }
    let archive = staged.join(name);
    let root = home_path.join("skills");
    fs::create_dir_all(&root).map_err(io_err("cannot open Her's user skills directory"))?;
    let root_meta = fs::symlink_metadata(&root).map_err(io_err("cannot verify Her's user skills directory"))?;
    if !root_meta.is_dir() || is_reparse_point(&root_meta) {
        return invalid("Her's user skills directory must not be a link");
    }
    let scratch = tempfile::Builder::new()
        .prefix(".skill-archive-")
        .tempdir_in(&root)
        .map_err(io_err("cannot stage the reviewed skill"))?;
    // ZIP reads seek. Verify and use the same private copy, not the original
    // path reopened after hashing or a buffer supplied by the confirmation.
    let mut copy = tempfile::tempfile_in(scratch.path()).map_err(io_err("cannot make an exact archive copy"))?;
    let input = open_regular_nofollow(&archive).map_err(io_err("cannot read the staged archive"))?;
    let (actual, _) = hash_read(input, MAX_ARCHIVE_BYTES, &mut copy)?;
    if actual != hash {
        return invalid("the staged archive changed; review it again");
    }
    copy.rewind().map_err(io_err("cannot read the reviewed archive copy"))?;
    let unpacked = scratch.path().join("unpacked");
    unpack_from(copy, &unpacked, true)?;
    let source_dir = find_skill_dir(&unpacked)?;
    let mut skill = read_entry(source_dir.join(SKILL_FILE), SkillScope::User);
    if skill.state == SkillState::Invalid {
        return invalid("the archive must contain a valid SKILL.md");
    }
    let folder = folder_name(&skill.name)
        .or_else(|| {
            (source_dir != unpacked)
                .then(|| source_dir.file_name().and_then(|name| name.to_str()).and_then(folder_name))
                .flatten()
        })
        .ok_or_else(|| InstallError::Invalid("the skill has no safe folder name".into()))?;
    if cfg!(windows) && !windows_file_name(&folder) {
        return invalid("the skill has no safe folder name on Windows");
    }
    let target = root.join(folder);
    skill.path = target.join(SKILL_FILE);
    // Do not report a malformed archive as ready to install.
    collect(&source_dir)?;
    Ok(Plan {
        scratch,
        root,
        source_dir,
        archive,
        archive_hash: actual,
        skill,
        target,
    })
}

// Linux/macOS/Windows no-clobber moves also protect against uncooperative
// local writers. This lock coordinates the server and CLI's own mutations.
pub(super) fn write_lock(root: &Path) -> Result<File, InstallError> {
    let home = root
        .parent()
        .ok_or_else(|| InstallError::Invalid("no user skills directory".into()))?;
    config_edit::lock(&root.join(".skill-mutations"), home)
        .map_err(|e| io_err("could not lock the user skills directory")(io::Error::other(e)))
}

fn promote(plan: &Plan, staged: &Path) -> Result<(), InstallError> {
    rename_noreplace(staged, &plan.target).map_err(|err| {
        if fs::symlink_metadata(&plan.target).is_ok() {
            conflict(plan)
        } else {
            io_err("cannot publish the reviewed skill without replacing another path")(err)
        }
    })
}

fn replace_checked(plan: &Plan, staged: &Path, expected: &[u8; 32], installed: &[u8; 32]) -> Result<(), InstallError> {
    // Preserve the exact directory taken out of the public name. Verify it
    // after moving, so a writer racing the earlier read cannot be trashed.
    let recovery = tempfile::Builder::new()
        .prefix(".skill-recovery-")
        .tempdir_in(&plan.root)
        .map_err(io_err("cannot keep a recoverable copy of the previous skill"))?
        .keep();
    let previous = recovery.join(plan.target.file_name().expect("target is a skill folder"));
    if let Err(err) = rename_noreplace(&plan.target, &previous) {
        let _ = fs::remove_dir(&recovery);
        return Err(io_err("could not reserve the reviewed skill for replacement")(err));
    }
    let result = (|| {
        if fingerprint(&previous)?.as_ref() != Some(expected) {
            return Err(conflict(plan));
        }
        promote(plan, staged)
    })();
    if let Err(err) = result {
        restore_previous(plan, &previous)?;
        let _ = fs::remove_dir(&recovery);
        return Err(err);
    }
    if !matches!(fingerprint(&plan.target), Ok(Some(actual)) if &actual == installed) {
        return Err(io_err(format!(
            "could not confirm the replacement; the previous skill is preserved at {}",
            previous.display()
        ))(io::Error::other("the installed skill changed")));
    }
    // Windows' shell only attempts to recycle the tree; it can delete it
    // irreversibly instead. Keep the private recovery copy there. On POSIX an
    // unsuccessful no-clobber Trash move (e.g. another volume) leaves it here.
    #[cfg(unix)]
    if crate::trash::Trash::system()
        .and_then(|trash| trash.put_reviewed(&previous, &plan.target))
        .is_ok()
    {
        let _ = fs::remove_dir(&recovery);
    }
    Ok(())
}

fn restore_previous(plan: &Plan, previous: &Path) -> Result<(), InstallError> {
    rename_noreplace(previous, &plan.target).map_err(io_err(format!(
        "the previous skill is preserved at {}; another path prevented its restoration",
        previous.display()
    )))
}

fn conflict(plan: &Plan) -> InstallError {
    InstallError::Conflict {
        name: plan.skill.name.clone(),
        path: plan.target.clone(),
    }
}

fn invalid<T>(message: &str) -> Result<T, InstallError> {
    Err(InstallError::Invalid(message.into()))
}

fn lower_hex(value: &str) -> bool {
    value.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn is_sha256(value: &str) -> bool {
    value.len() == 64 && lower_hex(value)
}

pub(super) fn windows_file_name(name: &str) -> bool {
    if name.is_empty()
        || name.ends_with([' ', '.'])
        || name
            .chars()
            .any(|c| matches!(c, '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*') || c.is_control())
    {
        return false;
    }
    let base = name
        .split('.')
        .next()
        .unwrap_or_default()
        .trim_end_matches(' ')
        .to_ascii_uppercase();
    if matches!(base.as_str(), "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$" | "CLOCK$") {
        return false;
    }
    !base
        .strip_prefix("COM")
        .or_else(|| base.strip_prefix("LPT"))
        .is_some_and(|n| matches!(n, "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"))
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn token(plan: &Plan, current: Option<&[u8; 32]>) -> String {
    static KEY: OnceLock<hmac::Key> = OnceLock::new();
    let key = KEY.get_or_init(|| hmac::Key::new(hmac::HMAC_SHA256, &rand::random::<[u8; 32]>()));
    let mut proof = hmac::Context::with_key(key);
    for value in [
        plan.archive.as_os_str().as_encoded_bytes(),
        plan.archive_hash.as_bytes(),
        plan.target.as_os_str().as_encoded_bytes(),
        current.map_or(&[][..], |v| v.as_slice()),
    ] {
        proof.update(&(value.len() as u64).to_le_bytes());
        proof.update(value);
    }
    hex(proof.sign().as_ref())
}

fn hash_read(mut input: impl Read, limit: u64, mut output: impl Write) -> Result<(String, u64), InstallError> {
    let mut digest = digest::Context::new(&digest::SHA256);
    let mut size = 0u64;
    let mut chunk = [0u8; 8192];
    loop {
        let n = input.read(&mut chunk).map_err(io_err("could not read the reviewed file"))?;
        if n == 0 {
            break;
        }
        size += n as u64;
        if size > limit {
            return invalid("a reviewed archive or skill exceeds its size limit");
        }
        digest.update(&chunk[..n]);
        output.write_all(&chunk[..n]).map_err(io_err("could not keep the reviewed file"))?;
    }
    Ok((hex(digest.finish().as_ref()), size))
}

fn fingerprint(target: &Path) -> Result<Option<[u8; 32]>, InstallError> {
    match fs::symlink_metadata(target) {
        Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(err) => return Err(io_err("could not verify the existing skill")(err)),
        Ok(meta) if !meta.is_dir() || is_reparse_point(&meta) => return invalid("the existing skill is not an unlinked directory"),
        Ok(_) => {}
    }
    open_regular_nofollow(&target.join(SKILL_FILE)).map_err(io_err("the existing directory has no unlinked SKILL.md to review"))?;
    let mut digest = digest::Context::new(&digest::SHA256);
    let mut total = 0;
    let mut count = 0;
    let mut visit = vec![(PathBuf::new(), 0)];
    while let Some((relative, depth)) = visit.pop() {
        let path = target.join(&relative);
        let metadata = fs::symlink_metadata(&path).map_err(io_err("could not verify a file in the existing skill"))?;
        if is_reparse_point(&metadata) {
            return invalid("links in the existing skill cannot be reviewed for replacement");
        }
        let name = relative.as_os_str().as_encoded_bytes();
        digest.update(&(name.len() as u64).to_le_bytes());
        digest.update(name);
        digest.update(&permissions(&metadata).to_le_bytes());
        if metadata.is_dir() {
            digest.update(b"D");
            let mut children = Vec::new();
            for entry in fs::read_dir(&path).map_err(io_err("could not review an existing skill directory"))? {
                let entry = entry.map_err(io_err("could not review an existing skill entry"))?;
                count += 1;
                if count > MAX_FILES || depth == MAX_DEPTH {
                    return invalid("the existing skill exceeds the replacement review limits");
                }
                children.push((relative.join(entry.file_name()), depth + 1));
            }
            children.sort_unstable_by(|a, b| b.0.cmp(&a.0));
            visit.extend(children);
        } else if metadata.is_file() {
            let file = open_regular_nofollow(&path).map_err(io_err("could not open a reviewed skill file"))?;
            let before = file.metadata().map_err(io_err("could not verify a reviewed skill file"))?;
            let (hash, size) = hash_read(&file, MAX_TOTAL_BYTES - total, io::sink())?;
            let after = file.metadata().map_err(io_err("could not recheck a reviewed skill file"))?;
            if metadata.len() != size
                || before.len() != size
                || after.len() != size
                || metadata.modified().ok() != before.modified().ok()
                || before.modified().ok() != after.modified().ok()
                || permissions(&metadata) != permissions(&before)
                || permissions(&before) != permissions(&after)
            {
                return invalid("an existing skill file changed during review");
            }
            total += size;
            digest.update(b"F");
            digest.update(&size.to_le_bytes());
            digest.update(hash.as_bytes());
        } else {
            return invalid("only regular files and directories can be reviewed for replacement");
        }
    }
    Ok(Some(digest.finish().as_ref().try_into().expect("SHA-256 always returns 32 bytes")))
}

fn permissions(meta: &fs::Metadata) -> u32 {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        meta.permissions().mode()
    }
    #[cfg(not(unix))]
    {
        u32::from(meta.permissions().readonly())
    }
}

#[cfg(all(test, any(target_os = "linux", target_os = "macos", windows)))]
mod tests {
    use super::*;

    #[test]
    fn windows_archive_names_exclude_aliases_and_streams() {
        for invalid in [
            "SKILL.md:other",
            "AUX.zip",
            "NuL",
            "COM¹.txt",
            "date.",
            "date ",
            "year\\2026",
            "nul .zip",
        ] {
            assert!(!windows_file_name(invalid), "{invalid}");
        }
        for allowed in ["SKILL.md", ".user-notes", "important-aux.md", "COM17", "周报"] {
            assert!(windows_file_name(allowed), "{allowed}");
        }
    }

    #[test]
    fn atomic_publication_and_recovery_never_clobber_existing_directories() {
        let fixture = tempfile::tempdir().unwrap();
        let root = fixture.path();
        let target = root.join("weekly");
        let occupied = root.join("occupied");
        let previous = root.join("previous");
        fs::create_dir(&target).unwrap();
        fs::create_dir(&occupied).unwrap();
        fs::write(target.join(SKILL_FILE), "the original skill").unwrap();

        // Even an empty directory at the new destination is not replaced.
        assert!(rename_noreplace(&target, &occupied).is_err());
        assert!(occupied.is_dir());
        assert_eq!(fs::read_to_string(target.join(SKILL_FILE)).unwrap(), "the original skill");

        // A new occupant may race with restoring the original from quarantine.
        rename_noreplace(&target, &previous).unwrap();
        fs::create_dir(&target).unwrap();
        fs::write(target.join(SKILL_FILE), "the other writer's skill").unwrap();
        assert!(rename_noreplace(&previous, &target).is_err());
        assert_eq!(fs::read_to_string(previous.join(SKILL_FILE)).unwrap(), "the original skill");
        assert_eq!(fs::read_to_string(target.join(SKILL_FILE)).unwrap(), "the other writer's skill");
    }

    #[test]
    fn conflict_proof_observes_live_files_after_moving_the_same_tree() {
        let fixture = tempfile::tempdir().unwrap();
        let target = fixture.path().join("weekly");
        let previous = fixture.path().join("previous");
        fs::create_dir(&target).unwrap();
        fs::write(target.join(SKILL_FILE), "skill").unwrap();
        let original = fingerprint(&target).unwrap().unwrap();
        rename_noreplace(&target, &previous).unwrap();
        assert_eq!(fingerprint(&previous).unwrap().unwrap(), original);
        fs::write(previous.join(".local-notes"), "the live tree changed").unwrap();
        assert_ne!(fingerprint(&previous).unwrap().unwrap(), original);
    }

    #[test]
    fn guarded_replacement_restores_a_tree_changed_after_the_initial_check() {
        let fixture = tempfile::tempdir().unwrap();
        let root = fixture.path();
        let scratch = tempfile::tempdir_in(root).unwrap();
        let staged = scratch.path().join("ready");
        let target = root.join("weekly");
        fs::create_dir(&target).unwrap();
        fs::write(target.join(SKILL_FILE), "---\nname: weekly\ndescription: Previous.\n---\n").unwrap();
        fs::create_dir(&staged).unwrap();
        fs::write(staged.join(SKILL_FILE), "---\nname: weekly\ndescription: Replacement.\n---\n").unwrap();
        let expected = fingerprint(&target).unwrap().unwrap();
        let installed = fingerprint(&staged).unwrap().unwrap();
        let skill = read_entry(target.join(SKILL_FILE), SkillScope::User);
        let plan = Plan {
            scratch,
            root: root.to_path_buf(),
            source_dir: PathBuf::new(),
            archive: PathBuf::new(),
            archive_hash: String::new(),
            skill,
            target: target.clone(),
        };

        fs::write(target.join("last-minute-note.txt"), "keep this edit").unwrap();
        assert!(matches!(
            replace_checked(&plan, &staged, &expected, &installed),
            Err(InstallError::Conflict { .. })
        ));
        assert_eq!(fs::read_to_string(target.join("last-minute-note.txt")).unwrap(), "keep this edit");
        assert!(staged.join(SKILL_FILE).is_file(), "stale replacement must not publish");
        assert!(
            !fs::read_dir(root)
                .unwrap()
                .flatten()
                .any(|e| e.file_name().to_string_lossy().starts_with(".skill-recovery-"))
        );
    }
}
