use crate::store::{Envelope, Store, append, checksum, head, nonce, page, put, value};
use age::x25519;
use chrono::{Datelike, FixedOffset, Timelike, Utc};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeSet, HashSet},
    env, fs,
    path::{Path, PathBuf},
    time::Duration,
};

type Failure = Box<dyn std::error::Error>;
const FORMAT: u32 = 1;
const PART_BYTES: usize = 16 * 1024 * 1024;

#[derive(Clone, Serialize, Deserialize)]
pub struct Part {
    pub name: String,
    pub size: u64,
    pub sha256: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Manifest {
    pub format: u32,
    pub id: String,
    pub generation: String,
    pub started: i64,
    pub base: Option<String>,
    pub after: i64,
    pub head: i64,
    pub weekly: bool,
    pub monthly: bool,
    pub parts: Vec<Part>,
}

#[derive(Serialize, Deserialize)]
struct Payload {
    id: String,
    generation: String,
    key_id: String,
    after: i64,
    head: i64,
    kind: String,
    records: Vec<Envelope>,
}

fn valid_id(id: &str) -> bool {
    !id.is_empty()
        && id.len() < 100
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
}

fn manifest(folder: &Path) -> Result<Manifest, Failure> {
    let m: Manifest = serde_json::from_slice(&fs::read(folder.join("manifest.json"))?)?;
    if m.format != FORMAT
        || !valid_id(&m.id)
        || m.base.as_ref().is_some_and(|b| !valid_id(b))
        || m.after < 0
        || m.head < m.after
        || m.parts.is_empty()
    {
        return Err("invalid backup manifest".into());
    }
    let mut unique = HashSet::new();
    for entry in &m.parts {
        if entry.name.contains("..")
            || !entry.name.ends_with(".zst.age")
            || !entry
                .name
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'.' || c == b'-')
            || !unique.insert(entry.name.clone())
        {
            return Err("invalid backup part".into());
        }
    }
    Ok(m)
}

fn checked(part: &Part, folder: &Path) -> Result<Vec<u8>, Failure> {
    let data = fs::read(folder.join(&part.name))?;
    if data.len() as u64 != part.size || checksum(&data) != part.sha256 {
        return Err("backup checksum mismatch".into());
    }
    Ok(data)
}

fn write_part(
    dest: &Path,
    m: &mut Manifest,
    key_id: &str,
    kind: &str,
    records: Vec<Envelope>,
    recipient: &x25519::Recipient,
) -> Result<(), Failure> {
    let payload = Payload {
        id: m.id.clone(),
        generation: m.generation.clone(),
        key_id: key_id.to_owned(),
        after: m.after,
        head: m.head,
        kind: kind.to_owned(),
        records,
    };
    let packed = zstd::encode_all(&serde_json::to_vec(&payload)?[..], 3)?;
    let bytes = age::encrypt(recipient, &packed)?;
    let name = format!("{}-{:05}.zst.age", kind, m.parts.len());
    let part = Part {
        name,
        size: bytes.len() as u64,
        sha256: checksum(&bytes),
    };
    fs::write(dest.join(&part.name), bytes)?;
    checked(&part, dest)?;
    m.parts.push(part);
    Ok(())
}

fn clock() -> chrono::DateTime<FixedOffset> {
    Utc::now().with_timezone(&FixedOffset::east_opt(8 * 3600).unwrap())
}

pub(crate) fn export(
    store: &Store,
    recipient: &x25519::Recipient,
    full: bool,
) -> Result<(PathBuf, Manifest), Failure> {
    let folder = store.dir.join("backups");
    fs::create_dir_all(&folder)?;
    let (generation, key_id, last, through) = {
        let db = store.database.lock().map_err(|_| "storage unavailable")?;
        (
            value(&db, "generation")?,
            value(&db, "key_id")?,
            value(&db, "base")?,
            head(&db)?,
        )
    };
    let previous = if !full && valid_id(&last) {
        let dir = folder.join(&last);
        manifest(&dir).ok().filter(|m| {
            m.generation == generation
                && m.base.is_none()
                && (env::var_os("TATO_GITHUB_REPO").is_none()
                    || dir.join("published.json").is_file())
                && m.id == last
                && m.head <= through
                && m.parts.iter().all(|part| checked(part, &dir).is_ok())
        })
    } else {
        None
    };
    let now = clock();
    let id = format!("{}-{}", now.format("%Y%m%d-%H%M%S"), &nonce()[..10]);
    let staging = folder.join(format!(".{id}"));
    let ready = folder.join(&id);
    fs::create_dir(&staging)?;
    let mut m = Manifest {
        format: FORMAT,
        id,
        started: now.timestamp(),
        generation,
        base: previous.as_ref().map(|p| p.id.clone()),
        after: previous.map(|p| p.head).unwrap_or(0),
        head: through,
        weekly: now.weekday().number_from_monday() == 7,
        monthly: now.day() == 1,
        parts: vec![],
    };
    // The journal is append-only. Capture a fixed high-water mark and release the
    // database lock between pages so client uploads can continue during compression.
    for kind in ["catalog", "user"] {
        let mut offset = if kind == "catalog" { m.after } else { 0 };
        let mut records = Vec::new();
        let mut bytes = 0;
        while offset < through {
            let rows = {
                let db = store.database.lock().map_err(|_| "storage unavailable")?;
                page(&db, offset, through, 512)?
            };
            if rows.is_empty() {
                return Err("incomplete journal".into());
            }
            for entry in rows {
                if entry.seq != offset + 1 {
                    return Err("journal gap".into());
                }
                offset = entry.seq;
                if entry.kind != kind {
                    continue;
                }
                bytes += entry.blob.len();
                records.push(entry);
                if bytes >= PART_BYTES {
                    write_part(
                        &staging,
                        &mut m,
                        &key_id,
                        kind,
                        std::mem::take(&mut records),
                        recipient,
                    )?;
                    bytes = 0;
                }
            }
        }
        write_part(&staging, &mut m, &key_id, kind, records, recipient)?;
    }
    fs::write(
        staging.join("manifest.json"),
        serde_json::to_vec_pretty(&m)?,
    )?;
    fs::rename(&staging, &ready)?;
    Ok((ready, m))
}

fn import_parts(
    tx: &Connection,
    folder: &Path,
    m: &Manifest,
    key: &x25519::Identity,
    catalog_only: bool,
) -> Result<(), Failure> {
    let mut kinds = HashSet::new();
    for part in &m.parts {
        let ciphertext = checked(part, folder)?;
        let compressed = age::decrypt(key, &ciphertext)?;
        let payload: Payload = serde_json::from_slice(&zstd::decode_all(&compressed[..])?)?;
        if m.id != payload.id
            || m.generation != payload.generation
            || m.head != payload.head
            || m.after != payload.after
            || !matches!(payload.kind.as_str(), "catalog" | "user")
        {
            return Err("wrong snapshot part".into());
        }
        if value(tx, "key_id")?.is_empty() {
            put(tx, "key_id", &payload.key_id)?;
        }
        if value(tx, "key_id")? != payload.key_id {
            return Err("mixed libraries".into());
        }
        kinds.insert(payload.kind.clone());
        if catalog_only && payload.kind != "catalog" {
            continue;
        }
        for record in payload.records {
            if record.kind != payload.kind
                || record.seq <= 0
                || record.seq > m.head
                || (record.kind == "catalog" && record.seq <= m.after)
            {
                return Err("invalid record in backup".into());
            }
            tx.execute(
                "INSERT INTO staging VALUES(?1,?2,?3,?4)",
                params![record.seq, record.id, record.kind, record.blob],
            )?;
        }
    }
    if kinds.len() != 2 {
        return Err("missing part set".into());
    }
    Ok(())
}

pub fn restore(target: &Path, folder: &Path, identity: &Path) -> Result<(), Failure> {
    if target.exists() {
        return Err("restore requires a new data directory".into());
    }
    let m = manifest(folder)?;
    let key = fs::read_to_string(identity)?
        .lines()
        .find(|s| s.starts_with("AGE-SECRET-KEY-"))
        .ok_or("missing age identity")?
        .parse::<x25519::Identity>()
        .map_err(|_| "invalid age identity")?;
    let scratch = target.with_extension(format!("restoring-{}", nonce()));
    let result = (|| -> Result<(), Failure> {
        let store = Store::open(&scratch)?;
        let mut db = store.database.lock().map_err(|_| "storage unavailable")?;
        let tx = db.transaction()?;
        tx.execute_batch("CREATE TEMP TABLE staging(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,kind TEXT,blob TEXT);")?;
        if let Some(id) = &m.base {
            let base_dir = folder.parent().ok_or("missing baseline")?.join(id);
            let base = manifest(&base_dir)?;
            if base.id != *id
                || base.head != m.after
                || base.generation != m.generation
                || base.base.is_some()
            {
                return Err("wrong baseline".into());
            }
            import_parts(&tx, &base_dir, &base, &key, true)?;
        } else if m.after != 0 {
            return Err("baseline expected".into());
        }
        import_parts(&tx, folder, &m, &key, false)?;
        {
            let mut stmt = tx.prepare("SELECT seq,id,kind,blob FROM staging ORDER BY seq")?;
            let mut rows = stmt.query([])?;
            while let Some(r) = rows.next()? {
                let env = Envelope {
                    seq: r.get(0)?,
                    id: r.get(1)?,
                    kind: r.get(2)?,
                    blob: r.get(3)?,
                };
                if append(&tx, &env, "restored").map_err(|_| "import failed")? != env.seq {
                    return Err("missing records in restore".into());
                }
            }
        }
        if head(&tx)? != m.head {
            return Err("wrong restored sequence".into());
        }
        put(&tx, "restored_from", &m.generation)?;
        put(&tx, "restored_head", &m.head.to_string())?;
        tx.commit()?;
        db.execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")?;
        Ok(())
    })();
    if let Err(error) = result {
        // Remove only files created by this restore attempt.
        for name in [
            "directory.sqlite",
            "directory.sqlite-shm",
            "directory.sqlite-wal",
        ] {
            let _ = fs::remove_file(scratch.join(name));
        }
        let _ = fs::remove_dir(scratch);
        return Err(error);
    }
    fs::rename(scratch, target)?;
    Ok(())
}

fn local_snapshot(store: &Store) -> Result<(), Failure> {
    let root = store.dir.join("local");
    fs::create_dir_all(&root)?;
    let stamp = clock().format("%Y%m%d-%H").to_string();
    let path = root.join(format!("{stamp}.sqlite"));
    if path.exists() {
        return Ok(());
    }
    let scratch = root.join(format!("{stamp}-{}.part", nonce()));
    {
        let input = Connection::open(store.dir.join("directory.sqlite"))?;
        input.backup("main", &scratch, None)?;
        let db = Connection::open(&scratch)?;
        db.execute_batch("DELETE FROM devices; DELETE FROM codes; DELETE FROM leases; VACUUM;")?;
    }
    fs::rename(&scratch, path)?;
    let mut files: Vec<_> = fs::read_dir(&root)?
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("sqlite"))
        .collect();
    files.sort();
    for p in files.into_iter().rev().skip(28) {
        fs::remove_file(p)?;
    }
    Ok(())
}

pub fn retained(list: &[Manifest]) -> BTreeSet<String> {
    let mut result = BTreeSet::new();
    let mut daily = HashSet::new();
    let mut weekly = HashSet::new();
    let mut monthly = HashSet::new();
    let mut items: Vec<_> = list.iter().collect();
    items.sort_by_key(|m| std::cmp::Reverse(m.started));
    for m in items {
        let Some(t) = chrono::DateTime::from_timestamp(m.started, 0) else {
            continue;
        };
        let local = t.with_timezone(&FixedOffset::east_opt(8 * 3600).unwrap());
        let day = daily.len() < 14 && daily.insert(local.date_naive());
        let week =
            m.base.is_none() && m.weekly && weekly.len() < 4 && weekly.insert(local.iso_week());
        let month = m.base.is_none()
            && m.monthly
            && monthly.len() < 3
            && monthly.insert((local.year(), local.month()));
        if day || week || month {
            result.insert(m.id.clone());
            if let Some(base) = &m.base {
                result.insert(base.clone());
            }
        }
    }
    result
}

fn perform(store: &Store, full: bool) -> Result<(), Failure> {
    let _guard = store
        .backup_lock
        .try_lock()
        .map_err(|_| "backup already running")?;
    {
        let db = store.database.lock().map_err(|_| "storage unavailable")?;
        put(&db, "backup_status", "running")?;
    }
    let lock = fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(store.dir.join("backup.lock"))?;
    lock.try_lock()?;
    local_snapshot(store)?;
    let key = env::var("TATO_BACKUP_RECIPIENT")
        .map_err(|_| "set TATO_BACKUP_RECIPIENT for encrypted exports")?
        .parse::<x25519::Recipient>()
        .map_err(|_| "invalid backup recipient")?;
    let now = clock();
    let full = full || now.day() == 1 || now.weekday().number_from_monday() == 7;
    let pending = {
        let db = store.database.lock().map_err(|_| "storage unavailable")?;
        value(&db, "pending_upload")?
    };
    let (dir, m) = if valid_id(&pending) {
        let path = store.dir.join("backups").join(&pending);
        let pending_manifest = manifest(&path)?;
        for part in &pending_manifest.parts {
            checked(part, &path)?;
        }
        (path, pending_manifest)
    } else {
        export(store, &key, full)?
    };
    if let Ok(repo) = env::var("TATO_GITHUB_REPO") {
        {
            let db = store.database.lock().map_err(|_| "storage unavailable")?;
            put(&db, "pending_upload", &m.id)?;
        }
        crate::github::publish(&repo, &dir, &m)?;
    } else if !pending.is_empty() {
        return Err("a remote backup is waiting for its repository".into());
    }
    let db = store.database.lock().map_err(|_| "storage unavailable")?;
    put(&db, "pending_upload", "")?;
    if m.base.is_none() {
        put(&db, "base", &m.id)?;
    }
    put(&db, "last_backup", &m.id)?;
    let day = chrono::DateTime::from_timestamp(m.started, 0)
        .ok_or("invalid backup timestamp")?
        .with_timezone(now.offset())
        .date_naive();
    put(&db, "daily", &day.to_string())?;
    drop(db);
    let snapshots = store.dir.join("backups");
    let all: Vec<_> = fs::read_dir(&snapshots)?
        .flatten()
        .filter_map(|e| {
            manifest(&e.path())
                .ok()
                .filter(|m| e.file_name() == std::ffi::OsStr::new(&m.id))
        })
        .collect();
    let keep = retained(&all);
    for old in all {
        if keep.contains(&old.id) || old.id == m.id {
            continue;
        }
        let root = snapshots.join(&old.id);
        if root.is_symlink() {
            continue;
        }
        crate::github::expire(&root, &old)?;
        let _ = fs::remove_file(root.join("upload.json"));
        for part in old.parts {
            fs::remove_file(root.join(part.name))?;
        }
        fs::remove_file(root.join("manifest.json"))?;
        let _ = fs::remove_dir(root);
    }
    Ok(())
}

pub fn run(store: &Store, full: bool) -> Result<(), String> {
    let result = perform(store, full);
    if let Ok(db) = store.database.lock() {
        let state = if result.is_ok() { "verified" } else { "failed" };
        let _ = put(&db, "backup_status", state);
    }
    result.map_err(|e| e.to_string())
}

pub fn schedule(store: Store) {
    tokio::spawn(async move {
        loop {
            let current = store.clone();
            let _ = tokio::task::spawn_blocking(move || {
                let now = clock();
                let last = current
                    .database
                    .lock()
                    .ok()
                    .and_then(|db| value(&db, "daily").ok());
                if now.hour().is_multiple_of(6) {
                    let _ = local_snapshot(&current);
                }
                if env::var_os("TATO_BACKUP_RECIPIENT").is_some()
                    && now.hour() >= 4
                    && last.as_deref() != Some(now.date_naive().to_string().as_str())
                {
                    let _ = run(&current, false);
                }
            })
            .await;
            tokio::time::sleep(Duration::from_secs(900)).await;
        }
    });
}
