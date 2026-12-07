//! Review and move only a selected bot's exact memory tree to Her's trash.

use std::fs;
use std::io::{self, Read};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use her_protocol::bot::{BotMemoryClearCommitParams, BotMemoryClearReceipt, BotMemoryClearReview};
use her_tools::files::{FileStamp, is_reparse_point, open_regular_nofollow, rename_noreplace};
use ring::{digest, hmac, rand};

use crate::paths::HerHome;

const MAX_BYTES: u64 = 64 << 20;
const MAX_ENTRIES: usize = 4096;
const MAX_DEPTH: usize = 16;

pub fn review(home: &HerHome, bot: &str) -> io::Result<BotMemoryClearReview> {
    let (root, dir) = target(home, bot)?;
    inspect(&root, &dir, bot)
}

pub fn commit(home: &HerHome, params: &BotMemoryClearCommitParams) -> io::Result<BotMemoryClearReceipt> {
    let bot = &params.bot_id;
    if params.digest.len() != 64 || !params.digest.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) {
        return Err(unsafe_memory());
    }
    let (root, dir) = target(home, bot)?;
    let reviewed = inspect(&root, &dir, bot)?;
    if reviewed.file_count == 0 || reviewed.digest != params.digest {
        return Err(changed());
    }
    let trash_root = root.join("trash");
    let trash = trash_root.join("memory");
    ensure_dir(&trash_root)?;
    ensure_dir(&trash)?;
    let archived = trash.join(format!("{bot}-{}", uuid::Uuid::now_v7()));
    rename_noreplace(&dir, &archived).map_err(|_| io::Error::other("cannot move the reviewed memory to the trash"))?;
    // A local edit can race even while Her itself is idle. Confirm the actual moved
    // bytes and tree before acknowledging; restore without overwriting any new folder.
    if inspect(&root, &archived, bot).as_ref().ok() != Some(&reviewed) {
        return match rename_noreplace(&archived, &dir) {
            Ok(()) => Err(changed()),
            Err(_) => Err(io::Error::other("the memory changed; the moved files are preserved in Her's trash")),
        };
    }
    Ok(BotMemoryClearReceipt { bot_id: bot.clone(), digest: reviewed.digest, file_count: reviewed.file_count, cleared: true })
}

fn target(home: &HerHome, bot: &str) -> io::Result<(PathBuf, PathBuf)> {
    if bot.is_empty() || bot.len() > 64 || !bot.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
        return Err(unsafe_memory());
    }
    direct_dir(home.root())?;
    let root = dunce::canonicalize(home.root())?;
    let bots = root.join("bots");
    let bot_dir = bots.join(bot);
    direct_dir(&bots)?;
    direct_dir(&bot_dir)?;
    // Bots are registered from bot.json; do not operate on a redirected config.
    open_regular_nofollow(&bot_dir.join("bot.json"))?;
    Ok((root, bot_dir.join(super::DIR)))
}

fn ensure_dir(path: &Path) -> io::Result<()> {
    match fs::create_dir(path) {
        Ok(()) => {}
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {}
        Err(e) => return Err(e),
    }
    direct_dir(path)
}

fn direct_dir(path: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(path)?;
    if !meta.is_dir() || is_reparse_point(&meta) {
        return Err(unsafe_memory());
    }
    Ok(())
}

fn inspect(root: &Path, dir: &Path, bot: &str) -> io::Result<BotMemoryClearReview> {
    let mut tree = Tree { hash: digest::Context::new(&digest::SHA256), entries: 0, count: 0, bytes: 0 };
    tree.add(bot.as_bytes());
    match direct_dir(dir) {
        Ok(()) => {
            if dunce::canonicalize(dir)? != dir || !dir.starts_with(root) {
                return Err(unsafe_memory());
            }
            tree.scan(dir, 0)?;
        }
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        Err(e) => return Err(e),
    }
    static KEY: OnceLock<Option<hmac::Key>> = OnceLock::new();
    let key = KEY.get_or_init(|| {
        let mut secret = [0_u8; 32];
        rand::SecureRandom::fill(&rand::SystemRandom::new(), &mut secret).ok()?;
        Some(hmac::Key::new(hmac::HMAC_SHA256, &secret))
    });
    let token = hmac::sign(key.as_ref().ok_or_else(unsafe_memory)?, tree.hash.finish().as_ref());
    let digest = token.as_ref().iter().map(|b| format!("{b:02x}")).collect();
    Ok(BotMemoryClearReview { bot_id: bot.to_string(), digest, file_count: tree.count, total_bytes: tree.bytes })
}

struct Tree {
    hash: digest::Context,
    entries: usize,
    count: u32,
    bytes: u64,
}

impl Tree {
    fn add(&mut self, field: &[u8]) {
        self.hash.update(&(field.len() as u64).to_be_bytes());
        self.hash.update(field);
    }

    fn scan(&mut self, dir: &Path, depth: usize) -> io::Result<()> {
        if depth > MAX_DEPTH {
            return Err(unsafe_memory());
        }
        direct_dir(dir)?;
        let capacity = MAX_ENTRIES - self.entries;
        let mut rows = fs::read_dir(dir)?.take(capacity + 1).collect::<io::Result<Vec<_>>>()?;
        if rows.len() > capacity {
            return Err(unsafe_memory());
        }
        self.entries += rows.len();
        rows.sort_by_key(fs::DirEntry::file_name);
        for row in rows {
            let name = row.file_name();
            self.add(name.to_str().ok_or_else(unsafe_memory)?.as_bytes());
            let path = row.path();
            let meta = fs::symlink_metadata(&path)?;
            if is_reparse_point(&meta) {
                return Err(unsafe_memory());
            }
            if meta.is_dir() {
                self.add(b"dir");
                self.scan(&path, depth + 1)?;
                self.add(b"end");
            } else {
                self.add(b"file");
                let mut file = open_regular_nofollow(&path)?;
                let before = FileStamp::of_file(&file)?;
                let remaining = MAX_BYTES - self.bytes;
                if before.size > remaining {
                    return Err(unsafe_memory());
                }
                self.hash.update(&before.size.to_be_bytes());
                let mut digest = digest::Context::new(&digest::SHA256);
                let mut chunk = [0_u8; 16 << 10];
                let mut read = 0_u64;
                while read <= remaining {
                    let n = file.read(&mut chunk)?;
                    if n == 0 {
                        break;
                    }
                    read += n as u64;
                    digest.update(&chunk[..n]);
                }
                if read != before.size || FileStamp::of_file(&file)? != before {
                    return Err(changed());
                }
                self.add(digest.finish().as_ref());
                self.count += 1;
                self.bytes += read;
            }
        }
        Ok(())
    }
}

fn unsafe_memory() -> io::Error {
    io::Error::other("the selected memory cannot be safely reviewed")
}

fn changed() -> io::Error {
    io::Error::other("the selected memory changed; review it again")
}
