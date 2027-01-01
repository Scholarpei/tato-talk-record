use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::AtomicBool;
use std::sync::Mutex;

/// The journal is metadata, never media. A runaway or malicious device must not
/// be able to fill the data volume and stall every other replica.
pub const MAX_JOURNAL_BYTES: i64 = 512 * 1024 * 1024;
pub const MAX_JOURNAL_RECORDS: i64 = 2_000_000;
/// A single paired device must not be able to consume the whole journal and
/// stall every other replica. Restored records are not attributed to a device.
pub const MAX_DEVICE_BYTES: i64 = 128 * 1024 * 1024;
pub const MAX_DEVICE_RECORDS: i64 = 500_000;

#[derive(Clone)]
pub struct Store {
    pub dir: PathBuf,
    pub database: Arc<Mutex<Connection>>,
    pub backup_lock: Arc<Mutex<()>>,
    pub backup_running: Arc<AtomicBool>,
}

#[derive(Clone, Serialize, Deserialize, Debug, PartialEq)]
pub struct Envelope {
    #[serde(default)]
    pub seq: i64,
    pub id: String,
    pub kind: String,
    pub blob: String,
    /// SHA-256 of the plaintext Change JSON. It lets a device retry an
    /// operation after a restore with a fresh random IV without the server
    /// treating the new ciphertext as a conflict.
    #[serde(default)]
    pub digest: String,
}

#[derive(Debug)]
pub enum Error {
    Auth,
    Conflict,
    Invalid,
    Busy,
    Quota,
    Storage,
}

impl From<rusqlite::Error> for Error {
    fn from(_: rusqlite::Error) -> Self {
        Error::Storage
    }
}

pub fn nonce() -> String {
    URL_SAFE_NO_PAD.encode(rand::random::<[u8; 32]>())
}

pub fn encode(bytes: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(bytes)
}

pub fn decode(text: &str) -> Result<Vec<u8>, base64::DecodeError> {
    URL_SAFE_NO_PAD.decode(text)
}

pub fn checksum(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}

/// The client identifies a library key with the same length-prefixed SHA-256
/// used for every other stable identifier in the app. The server only ever
/// sees this digest during pairing, so it can verify an escrowed key without
/// storing the key itself.
pub fn library_key_id(key: &str) -> String {
    checksum(format!("{}:library{}:{}", "library".len(), key.len(), key).as_bytes())
}

/// Minimum AEAD payload accepted from a client: 12-byte IV, 16-byte tag and at
/// least one byte of plaintext. A shorter blob can never decrypt successfully.
const MIN_ENVELOPE_BYTES: usize = 12 + 16 + 1;

/// Strictly decode a client envelope. The previous check only looked at the
/// character class and length, so a 36-character "AAAA..." blob was stored even
/// though it decodes to 27 bytes and can never pass AES-GCM.
pub fn valid_envelope(item: &Envelope) -> bool {
    if item.id.is_empty()
        || item.id.len() > 96
        || !item.id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        || !matches!(item.kind.as_str(), "catalog" | "user")
        || (!item.digest.is_empty()
            && (item.digest.len() != 64
                || !item.digest.bytes().all(|b| b.is_ascii_hexdigit())))
    {
        return false;
    }
    match URL_SAFE_NO_PAD.decode(&item.blob) {
        Ok(decoded) => decoded.len() >= MIN_ENVELOPE_BYTES,
        Err(_) => false,
    }
}

pub fn value(db: &Connection, name: &str) -> rusqlite::Result<String> {
    Ok(db
        .query_row("SELECT value FROM meta WHERE name=?1", [name], |row| {
            row.get(0)
        })
        .optional()?
        .unwrap_or_default())
}

pub fn put(db: &Connection, name: &str, value: &str) -> rusqlite::Result<()> {
    db.execute("INSERT OR REPLACE INTO meta VALUES(?1,?2)", [name, value])?;
    Ok(())
}

pub fn head(db: &Connection) -> rusqlite::Result<i64> {
    db.query_row("SELECT COALESCE(MAX(seq),0) FROM changes", [], |r| r.get(0))
}

pub fn page(
    db: &Connection,
    after: i64,
    up_to: i64,
    limit: i64,
) -> rusqlite::Result<Vec<Envelope>> {
    let mut stmt = db.prepare(
        "SELECT seq,id,kind,blob,digest FROM changes WHERE seq>?1 AND seq<=?2 ORDER BY seq LIMIT ?3",
    )?;
    let rows = stmt.query_map(params![after, up_to, limit], |r| {
        Ok(Envelope {
            seq: r.get(0)?,
            id: r.get(1)?,
            kind: r.get(2)?,
            blob: r.get(3)?,
            digest: r.get(4)?,
        })
    })?;
    let mut size = 0;
    let mut result = Vec::new();
    for row in rows {
        let record = row?;
        if size > 0 && size + record.blob.len() > 4_000_000 {
            break;
        }
        size += record.blob.len();
        result.push(record);
    }
    Ok(result)
}

pub fn append(db: &Connection, item: &Envelope, device: &str) -> Result<i64, Error> {
    if !valid_envelope(item) || item.blob.len() > 4_000_000 {
        return Err(Error::Invalid);
    }
    // The journal can grow to millions of rows. Keep the byte counter in meta
    // instead of scanning the whole table for every appended record.
    let records = head(db)?;
    let bytes = value(db, "journal_bytes")?
        .parse::<i64>()
        .unwrap_or(0);
    if records >= MAX_JOURNAL_RECORDS || bytes + item.blob.len() as i64 > MAX_JOURNAL_BYTES {
        return Err(Error::Quota);
    }
    let previous = db
        .query_row(
            "SELECT seq,kind,blob,device,digest FROM changes WHERE id=?1",
            [&item.id],
            |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, String>(4)?,
                ))
            },
        )
        .optional()?;
    if let Some((seq, kind, blob, original, previous_digest)) = previous {
        let same_digest = !item.digest.is_empty()
            && !previous_digest.is_empty()
            && item.digest == previous_digest;
        if kind != item.kind
            || (!same_digest && blob != item.blob)
            || (original != device && original != "restored")
        {
            return Err(Error::Conflict);
        }
        return Ok(seq);
    }
    let usage = db
        .query_row(
            "SELECT bytes,records FROM devices WHERE id=?1",
            [device],
            |row| Ok((row.get::<_, i64>(0)?, row.get::<_, i64>(1)?)),
        )
        .optional()?;
    if let Some((bytes_used, records_used)) = usage {
        if records_used >= MAX_DEVICE_RECORDS
            || bytes_used + item.blob.len() as i64 > MAX_DEVICE_BYTES
        {
            return Err(Error::Quota);
        }
    }
    db.execute(
        "INSERT INTO changes(id,kind,blob,device,digest) VALUES(?1,?2,?3,?4,?5)",
        params![item.id, item.kind, item.blob, device, item.digest],
    )?;
    let seq = db.last_insert_rowid();
    put(
        db,
        "journal_bytes",
        &(bytes + item.blob.len() as i64).to_string(),
    )?;
    db.execute(
        "UPDATE devices SET bytes=bytes+?1, records=records+1 WHERE id=?2",
        params![item.blob.len() as i64, device],
    )?;
    Ok(seq)
}

impl Store {
    pub fn open(dir: &Path) -> Result<Self, Box<dyn std::error::Error>> {
        std::fs::create_dir_all(dir)?;
        let connection = Connection::open(dir.join("directory.sqlite"))?;
        connection.busy_timeout(std::time::Duration::from_secs(8))?;
        connection.execute_batch(
            "PRAGMA journal_mode=WAL;
             PRAGMA synchronous=FULL;
             CREATE TABLE IF NOT EXISTS meta(name TEXT PRIMARY KEY,value TEXT NOT NULL);
             CREATE TABLE IF NOT EXISTS codes(hash TEXT PRIMARY KEY,admin INTEGER NOT NULL,expires INTEGER NOT NULL);
             CREATE TABLE IF NOT EXISTS devices(
               id TEXT PRIMARY KEY,name TEXT NOT NULL,hash TEXT NOT NULL UNIQUE,admin INTEGER NOT NULL,
               bytes INTEGER NOT NULL DEFAULT 0,records INTEGER NOT NULL DEFAULT 0
             );
             CREATE TABLE IF NOT EXISTS changes(
               seq INTEGER PRIMARY KEY,id TEXT NOT NULL UNIQUE,kind TEXT NOT NULL,blob TEXT NOT NULL,
               device TEXT NOT NULL,digest TEXT NOT NULL DEFAULT ''
             );
             CREATE TABLE IF NOT EXISTS leases(
               scope TEXT NOT NULL,start INTEGER NOT NULL,end INTEGER NOT NULL,owner TEXT NOT NULL,
               lease TEXT PRIMARY KEY,expires INTEGER NOT NULL
             );"
        )?;
        connection.execute(
            "INSERT OR IGNORE INTO meta VALUES('generation',?1)",
            [nonce()],
        )?;
        let has_digest = connection
            .query_row(
                "SELECT 1 FROM pragma_table_info('changes') WHERE name='digest'",
                [],
                |row| row.get::<_, i64>(0),
            )
            .optional()?
            .is_some();
        if !has_digest {
            connection.execute(
                "ALTER TABLE changes ADD COLUMN digest TEXT NOT NULL DEFAULT ''",
                [],
            )?;
        }
        for column in ["bytes", "records"] {
            let present = connection
                .query_row(
                    "SELECT 1 FROM pragma_table_info('devices') WHERE name=?1",
                    [column],
                    |row| row.get::<_, i64>(0),
                )
                .optional()?
                .is_some();
            if !present {
                connection.execute(
                    &format!("ALTER TABLE devices ADD COLUMN {column} INTEGER NOT NULL DEFAULT 0"),
                    [],
                )?;
                // Backfill existing devices from the journal. Records restored
                // from a backup have device='restored' and stay unattributed.
                connection.execute(
                    "UPDATE devices SET
                       bytes=COALESCE((SELECT SUM(LENGTH(blob)) FROM changes WHERE device=devices.id),0),
                       records=COALESCE((SELECT COUNT(*) FROM changes WHERE device=devices.id),0)",
                    [],
                )?;
            }
        }
        if value(&connection, "journal_bytes")?.is_empty() {
            let bytes: i64 = connection.query_row(
                "SELECT COALESCE(SUM(LENGTH(blob)),0) FROM changes",
                [],
                |row| row.get(0),
            )?;
            put(&connection, "journal_bytes", &bytes.to_string())?;
        }
        Ok(Store {
            dir: dir.to_path_buf(),
            database: Arc::new(Mutex::new(connection)),
            backup_lock: Arc::new(Mutex::new(())),
            backup_running: Arc::new(AtomicBool::new(false)),
        })
    }

    /// Cheap pre-flight check used before an HTTP body is buffered. Handlers
    /// still authenticate inside their write transaction.
    pub fn authorized(&self, token: &str, requires_admin: bool) -> bool {
        let Ok(db) = self.database.lock() else {
            return false;
        };
        db.query_row(
            "SELECT id FROM devices WHERE hash=?1 AND (admin=1 OR ?2=0)",
            params![checksum(token.as_bytes()), requires_admin],
            |row| row.get::<_, String>(0),
        )
        .optional()
        .ok()
        .flatten()
        .is_some()
    }

    pub fn pair_code(&self, admin: bool) -> rusqlite::Result<String> {
        let code = URL_SAFE_NO_PAD.encode(rand::random::<[u8; 16]>());
        let db = self.database.lock().expect("database lock");
        db.execute("DELETE FROM codes WHERE expires<=unixepoch()", [])?;
        db.execute(
            "INSERT INTO codes VALUES(?1,?2,unixepoch()+600)",
            params![checksum(code.as_bytes()), admin],
        )?;
        Ok(code)
    }

    pub fn transaction<T>(
        &self,
        f: impl FnOnce(&Connection) -> Result<T, Error>,
    ) -> Result<T, Error> {
        let mut db = self.database.lock().map_err(|_| Error::Storage)?;
        let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
        let result = f(&tx)?;
        tx.commit()?;
        Ok(result)
    }
}
