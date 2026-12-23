use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use rusqlite::{Connection, OptionalExtension, TransactionBehavior, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

#[derive(Clone)]
pub struct Store {
    pub dir: PathBuf,
    pub database: Arc<Mutex<Connection>>,
    pub backup_lock: Arc<Mutex<()>>,
}

#[derive(Clone, Serialize, Deserialize, Debug, PartialEq)]
pub struct Envelope {
    #[serde(default)]
    pub seq: i64,
    pub id: String,
    pub kind: String,
    pub blob: String,
}

#[derive(Debug)]
pub enum Error {
    Auth,
    Conflict,
    Invalid,
    Busy,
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

pub fn checksum(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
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
        "SELECT seq,id,kind,blob FROM changes WHERE seq>?1 AND seq<=?2 ORDER BY seq LIMIT ?3",
    )?;
    let rows = stmt.query_map(params![after, up_to, limit], |r| {
        Ok(Envelope {
            seq: r.get(0)?,
            id: r.get(1)?,
            kind: r.get(2)?,
            blob: r.get(3)?,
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
    if item.id.is_empty()
        || item.id.len() > 96
        || !matches!(item.kind.as_str(), "catalog" | "user")
        || !(36..=4_000_000).contains(&item.blob.len())
        || !item
            .blob
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return Err(Error::Invalid);
    }
    let previous = db
        .query_row(
            "SELECT seq,kind,blob,device FROM changes WHERE id=?1",
            [&item.id],
            |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                ))
            },
        )
        .optional()?;
    if let Some((seq, kind, blob, original)) = previous {
        if kind != item.kind || blob != item.blob || (original != device && original != "restored")
        {
            return Err(Error::Conflict);
        }
        return Ok(seq);
    }
    db.execute(
        "INSERT INTO changes(id,kind,blob,device) VALUES(?1,?2,?3,?4)",
        params![item.id, item.kind, item.blob, device],
    )?;
    Ok(db.last_insert_rowid())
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
               id TEXT PRIMARY KEY,name TEXT NOT NULL,hash TEXT NOT NULL UNIQUE,admin INTEGER NOT NULL
             );
             CREATE TABLE IF NOT EXISTS changes(
               seq INTEGER PRIMARY KEY,id TEXT NOT NULL UNIQUE,kind TEXT NOT NULL,blob TEXT NOT NULL,device TEXT NOT NULL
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
        Ok(Store {
            dir: dir.to_path_buf(),
            database: Arc::new(Mutex::new(connection)),
            backup_lock: Arc::new(Mutex::new(())),
        })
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
