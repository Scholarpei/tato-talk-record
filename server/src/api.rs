use crate::{
    backup,
    store::{
        Envelope, Error, Store, append, checksum, decode, encode, head, library_key_id, nonce,
        page, put, value,
    },
};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, Query, Request, State},
    http::{HeaderMap, StatusCode},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use std::sync::atomic::Ordering;
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::sync::Semaphore;

type Reply = Result<Json<Value>, Error>;

static REQUEST_SLOTS: OnceLock<Arc<Semaphore>> = OnceLock::new();

struct BackupFlag(Arc<std::sync::atomic::AtomicBool>);

impl Drop for BackupFlag {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

impl IntoResponse for Error {
    fn into_response(self) -> Response {
        let (code, message) = match self {
            Error::Auth => (StatusCode::UNAUTHORIZED, "authorization required"),
            Error::Invalid => (StatusCode::BAD_REQUEST, "invalid request"),
            Error::Conflict => (StatusCode::CONFLICT, "version or operation conflict"),
            Error::Busy => (StatusCode::TOO_MANY_REQUESTS, "busy"),
            Error::Quota => (StatusCode::INSUFFICIENT_STORAGE, "journal quota exceeded"),
            Error::Storage => (StatusCode::INTERNAL_SERVER_ERROR, "storage unavailable"),
        };
        (code, Json(json!({ "error":message }))).into_response()
    }
}

fn bearer(headers: &HeaderMap) -> Option<String> {
    headers
        .get("authorization")
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "))
        .filter(|token| !token.is_empty() && token.len() <= 128)
        .map(str::to_owned)
}

/// Authenticate before an extractor buffers the request body, and bound the
/// number of in-flight requests. Handlers still authenticate inside their
/// transaction so a revoked device cannot win a race with the pre-flight check.
async fn gate(State(store): State<Store>, request: Request, next: Next) -> Response {
    if request.uri().path() == "/v1/devices/pair" {
        return next.run(request).await;
    }
    let Some(token) = bearer(request.headers()) else {
        return Error::Auth.into_response();
    };
    let slots = REQUEST_SLOTS.get_or_init(|| Arc::new(Semaphore::new(64))).clone();
    let Ok(_permit) = slots.try_acquire_owned() else {
        return Error::Busy.into_response();
    };
    let probe = store.clone();
    let authorized = tokio::task::spawn_blocking(move || probe.authorized(&token, false))
        .await
        .unwrap_or(false);
    if !authorized {
        return Error::Auth.into_response();
    }
    tokio::time::timeout(Duration::from_secs(30), next.run(request))
        .await
        .unwrap_or_else(|_| Error::Busy.into_response())
}

pub fn router(store: Store) -> Router {
    Router::new()
        .route(
            "/v1/devices/pair",
            post(pair).layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .route("/v1/devices", get(devices))
        .route("/v1/devices/{id}", delete(revoke))
        .route("/v1/snapshot", get(changes))
        .route("/v1/changes", get(changes))
        .route(
            "/v1/replace",
            post(replace).layer(DefaultBodyLimit::max(5 * 1024 * 1024)),
        )
        .route(
            "/v1/operations",
            post(operations).layer(DefaultBodyLimit::max(5 * 1024 * 1024)),
        )
        .route(
            "/v1/index-leases",
            post(lease).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .route("/v1/status", get(status))
        .route(
            "/v1/library-key",
            post(escrow_library_key).layer(DefaultBodyLimit::max(1024)),
        )
        .route(
            "/v1/backups",
            post(run_backup).layer(DefaultBodyLimit::max(64 * 1024)),
        )
        .layer(middleware::from_fn_with_state(store.clone(), gate))
        .with_state(store)
}

fn auth(db: &Connection, headers: &HeaderMap, requires_admin: bool) -> Result<String, Error> {
    let token = headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .ok_or(Error::Auth)?;
    db.query_row(
        "SELECT id FROM devices WHERE hash=?1 AND (admin=1 OR ?2=0)",
        params![checksum(token.as_bytes()), requires_admin],
        |row| row.get(0),
    )
    .optional()?
    .ok_or(Error::Auth)
}

#[derive(Deserialize)]
struct Pair {
    code: String,
    device: String,
    name: String,
    key_id: String,
    #[serde(default)]
    generation: String,
}

async fn pair(State(store): State<Store>, Json(body): Json<Pair>) -> Reply {
    if body.name.len() > 256
        || body.device.is_empty()
        || body.device.len() > 100
        || !body
            .device
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
        || body.key_id.len() != 64
        || !body.key_id.bytes().all(|c| c.is_ascii_hexdigit())
    {
        return Err(Error::Invalid);
    }
    store.transaction(|db| {
        let hash = checksum(body.code.as_bytes());
        let admin: bool = db
            .query_row(
                "SELECT admin FROM codes WHERE hash=?1 AND expires>unixepoch()",
                [&hash],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Auth)?;
        let key = value(db, "key_id")?;
        let generation = value(db, "generation")?;
        let restored_from = value(db, "restored_from")?;
        if !body.generation.is_empty() && body.generation != generation && body.generation != restored_from {
            return Err(Error::Conflict);
        }
        if !key.is_empty() && key != body.key_id {
            return Err(Error::Conflict);
        }
        // A non-admin pairing code may create a new device, but it must never
        // replace an existing row: doing so would revoke that device's token and
        // could silently demote the only administrator.
        let existing: Option<bool> = db
            .query_row(
                "SELECT admin FROM devices WHERE id=?1",
                [&body.device],
                |row| row.get(0),
            )
            .optional()?;
        if existing.is_some() && !admin {
            return Err(Error::Conflict);
        }
        let token = nonce();
        put(db, "key_id", &body.key_id)?;
        db.execute("DELETE FROM codes WHERE hash=?1", [hash])?;
        db.execute(
            "INSERT INTO devices(id,name,hash,admin) VALUES(?1,?2,?3,?4)
             ON CONFLICT(id) DO UPDATE SET name=excluded.name,hash=excluded.hash,admin=excluded.admin",
            params![body.device, body.name, checksum(token.as_bytes()), admin],
        )?;
        Ok(Json(
            json!({"generation":generation, "token":token,"admin":admin,
                "escrowRequested": escrow_requested(db)?,
                "restoredFrom":restored_from,"restoredHead":value(db,"restored_head")?.parse::<i64>().unwrap_or(0)}),
        ))
    })
}

#[derive(Deserialize)]
struct Replacement {
    generation: String,
    head: i64,
    prefix: i64,
    prefix_id: String,
    batch: String,
    offset: i64,
    total: i64,
    records: Vec<Envelope>,
}

async fn replace(
    State(store): State<Store>,
    headers: HeaderMap,
    Json(req): Json<Replacement>,
) -> Reply {
    tokio::task::spawn_blocking(move || replace_batch(&store, &headers, req))
        .await
        .map_err(|_| Error::Storage)?
}

fn replace_batch(store: &Store, headers: &HeaderMap, req: Replacement) -> Reply {
    use crate::store::{
        MAX_DEVICE_BYTES, MAX_DEVICE_RECORDS, MAX_JOURNAL_BYTES, MAX_JOURNAL_RECORDS,
        valid_envelope,
    };
    if req.batch.is_empty()
        || req.batch.len() > 96
        || req.records.len() > 128
        || !(0..req.head).contains(&req.prefix)
        || !(0..=MAX_DEVICE_RECORDS).contains(&req.total)
        || !(0..=req.total).contains(&req.offset)
        || req.offset + req.records.len() as i64 > req.total
        || req.prefix > MAX_JOURNAL_RECORDS - req.total
        || req.prefix + req.total == 0
    {
        return Err(Error::Invalid);
    }
    let validate = |db: &Connection| -> Result<String, Error> {
        let owner = auth(db, headers, true)?;
        if value(db, "generation")? != req.generation
            || head(db)? != req.head
            || !value(db, "pending_upload")?.is_empty()
            || (req.prefix > 0
                && !db.query_row(
                    "SELECT EXISTS(SELECT 1 FROM changes WHERE seq=?1 AND id=?2)",
                    params![req.prefix, req.prefix_id],
                    |row| row.get::<_, bool>(0),
                )?)
        {
            return Err(Error::Conflict);
        }
        Ok(owner)
    };
    // Staging belongs to this SQLite connection only. It never enters a snapshot or the live feed.
    let _guard = store.backup_lock.try_lock().map_err(|_| Error::Busy)?;
    let lock = std::fs::OpenOptions::new()
        .create(true)
        .truncate(false)
        .write(true)
        .open(store.dir.join("backup.lock"))
        .map_err(|_| Error::Storage)?;
    lock.try_lock().map_err(|_| Error::Busy)?;
    store.transaction(|db| {
        let owner = validate(db)?;
        if req.offset == 0 {
            db.execute_batch("DROP TABLE IF EXISTS temp.incoming;
                CREATE TEMP TABLE incoming(n INTEGER PRIMARY KEY,id TEXT UNIQUE,kind TEXT,blob TEXT,digest TEXT);
                DROP TABLE IF EXISTS temp.transfer;
                CREATE TEMP TABLE transfer(owner TEXT,batch TEXT,prefix INTEGER,total INTEGER,head INTEGER,bytes INTEGER);")?;
            db.execute("INSERT INTO transfer VALUES(?,?,?,?,?,0)", params![owner,req.batch,req.prefix,req.total,req.head])?;
        }
        let mut bytes: i64 = db.query_row("SELECT bytes FROM transfer WHERE owner=? AND batch=? AND prefix=? AND total=?
            AND head=? AND (SELECT count(*) FROM incoming)=?", params![owner,req.batch,req.prefix,req.total,req.head,req.offset],
            |r| r.get(0)).optional()?.ok_or(Error::Conflict)?;
        for record in &req.records {
            if !valid_envelope(record) || record.blob.len() > 4_000_000 { return Err(Error::Invalid); }
            bytes += record.blob.len() as i64;
            if bytes > MAX_DEVICE_BYTES { return Err(Error::Quota); }
            db.execute("INSERT INTO incoming(id,kind,blob,digest) VALUES(?,?,?,?)",
                params![record.id,record.kind,record.blob,record.digest])?;
        }
        db.execute("UPDATE transfer SET bytes=?", [bytes])?;
        Ok(())
    })?;
    let received = req.offset + req.records.len() as i64;
    if received < req.total {
        return Ok(Json(json!({"received":received})));
    }
    backup::before_replace(store).map_err(|_| Error::Storage)?;
    store.transaction(|db| {
        let owner = validate(db)?;
        db.execute("DELETE FROM changes WHERE seq>?", [req.prefix])?;
        db.execute("INSERT INTO changes(seq,id,kind,blob,device,digest)
            SELECT ?+n,id,kind,blob,?,digest FROM incoming", params![req.prefix,owner])?;
        let bytes: i64 = db.query_row("SELECT sum(length(blob)) FROM changes", [], |r| r.get(0))?;
        if bytes > MAX_JOURNAL_BYTES { return Err(Error::Quota); }
        db.execute_batch("UPDATE devices SET bytes=coalesce((SELECT sum(length(blob)) FROM changes WHERE device=devices.id),0),
            records=(SELECT count(*) FROM changes WHERE device=devices.id);
            DELETE FROM leases; DROP TABLE temp.incoming; DROP TABLE temp.transfer;")?;
        if db.query_row("SELECT bytes>? OR records>? FROM devices WHERE id=?",
            params![MAX_DEVICE_BYTES,MAX_DEVICE_RECORDS,owner], |r| r.get::<_,bool>(0))? { return Err(Error::Quota); }
        let generation = nonce();
        put(db,"journal_bytes",&bytes.to_string())?;
        put(db,"generation",&generation)?;
        for key in ["base","daily","restored_from","restored_head"] { put(db,key,"")?; }
        Ok(Json(json!({"received":received,"generation":generation})))
    })
}

async fn devices(State(store): State<Store>, headers: HeaderMap) -> Reply {
    store.transaction(|db| {
        auth(db, &headers, false)?;
        let mut stmt = db.prepare("SELECT id,name,admin FROM devices ORDER BY name")?;
        let list = stmt.query_map([], |row| {
            Ok(json!({"id":row.get::<_,String>(0)?,"name":row.get::<_,String>(1)?,"admin":row.get::<_,bool>(2)?}))
        })?.collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(Json(json!(list)))
    })
}

async fn revoke(State(store): State<Store>, headers: HeaderMap, Path(id): Path<String>) -> Reply {
    store.transaction(|db| {
        auth(db, &headers, true)?;
        db.execute("DELETE FROM devices WHERE id=?1", [&id])?;
        db.execute("DELETE FROM leases WHERE owner=?1", [&id])?;
        Ok(Json(json!({"ok":true})))
    })
}

#[derive(Deserialize)]
struct Pull {
    generation: String,
    after: i64,
    limit: Option<i64>,
    through: Option<i64>,
}

async fn changes(
    State(store): State<Store>,
    headers: HeaderMap,
    Query(query): Query<Pull>,
) -> Reply {
    store.transaction(|db| {
        auth(db, &headers, false)?;
        let latest = head(db)?;
        let through = query.through.unwrap_or(latest);
        if value(db, "generation")? != query.generation
            || query.after > through
            || through > latest
            || query.after < 0
        {
            return Err(Error::Conflict);
        }
        let records = page(
            db,
            query.after,
            through,
            query.limit.unwrap_or(64).clamp(1, 256),
        )?;
        Ok(Json(
            json!({"generation":query.generation,"head":through,"records":records,
                "escrowRequested": escrow_requested(db)?}),
        ))
    })
}

#[derive(Deserialize)]
struct Push {
    generation: String,
    records: Vec<Envelope>,
}

async fn operations(
    State(store): State<Store>,
    headers: HeaderMap,
    Json(push): Json<Push>,
) -> Reply {
    if push.records.is_empty() || push.records.len() > 128 {
        return Err(Error::Invalid);
    }
    store.transaction(|db| {
        let device = auth(db, &headers, false)?;
        if value(db, "generation")? != push.generation {
            return Err(Error::Conflict);
        }
        let mut receipts = Vec::new();
        for entry in &push.records {
            let seq = append(db, entry, &device)?;
            receipts.push(json!({"id":entry.id,"seq":seq}));
        }
        Ok(Json(json!({"receipts":receipts})))
    })
}

#[derive(Deserialize)]
struct Lease {
    scope: String,
    start: i64,
    end: i64,
    #[serde(default)]
    previous: String,
    #[serde(default)]
    release: bool,
}

async fn lease(State(store): State<Store>, headers: HeaderMap, Json(req): Json<Lease>) -> Reply {
    if req.start >= req.end || req.scope.is_empty() || req.scope.len() > 128 {
        return Err(Error::Invalid);
    }
    store.transaction(|db| {
        let owner = auth(db, &headers, false)?;
        db.execute("DELETE FROM leases WHERE expires<=unixepoch()", [])?;
        if !req.previous.is_empty() {
            let changed = db.execute(
                "DELETE FROM leases WHERE lease=?1 AND owner=?2 AND scope=?3",
                params![req.previous, owner, req.scope],
            )?;
            if changed != 1 {
                return Err(Error::Conflict);
            }
        }
        if req.release {
            return Ok(Json(json!({"released":true})));
        }
        if db.query_row(
            "SELECT EXISTS(SELECT 1 FROM leases WHERE scope=?1 AND start<?2 AND end>?3)",
            params![req.scope, req.end, req.start],
            |r| r.get::<_, bool>(0),
        )? {
            return Err(Error::Busy);
        }
        let id = nonce();
        db.execute(
            "INSERT INTO leases VALUES(?1,?2,?3,?4,?5,unixepoch()+120)",
            params![req.scope, req.start, req.end, owner, id],
        )?;
        Ok(Json(json!({"lease":id,"seconds":120})))
    })
}

async fn status(State(store): State<Store>, headers: HeaderMap) -> Reply {
    store.transaction(|db| {
        auth(db, &headers, false)?;
        Ok(Json(
            json!({"generation":value(db,"generation")?, "head":head(db)?,
                "last_backup":value(db,"last_backup")?, "backup_status":value(db,"backup_status")?,
                "last_local":value(db,"last_local")?,
                "escrowed": !value(db,"library_key_escrow")?.is_empty()}),
        ))
    })
}

#[derive(Deserialize)]
struct LibraryKey {
    key: String,
}

fn backup_recipient() -> Option<age::x25519::Recipient> {
    std::env::var("TATO_BACKUP_RECIPIENT").ok()?.parse().ok()
}

fn escrow_requested(db: &rusqlite::Connection) -> Result<bool, Error> {
    Ok(backup_recipient().is_some() && value(db, "library_key_escrow")?.is_empty())
}

/// Escrow the client library key under the configured age recipient. The
/// server never keeps the plaintext key: it encrypts it immediately and only
/// stores the ciphertext, which the offline age identity can recover during a
/// restore. This closes the gap where a backup was unusable after every paired
/// device was lost.
async fn escrow_library_key(
    State(store): State<Store>,
    headers: HeaderMap,
    Json(body): Json<LibraryKey>,
) -> Reply {
    if body.key.len() != 43 {
        return Err(Error::Invalid);
    }
    if decode(&body.key).map_err(|_| Error::Invalid)?.len() != 32 {
        return Err(Error::Invalid);
    }
    let recipient = backup_recipient().ok_or(Error::Invalid)?;
    store.transaction(|db| {
        auth(db, &headers, false)?;
        let expected = value(db, "key_id")?;
        if expected.is_empty() || library_key_id(&body.key) != expected {
            return Err(Error::Conflict);
        }
        let existing = value(db, "library_key_escrow")?;
        if !existing.is_empty() {
            return if value(db, "library_key_escrow_id")? == expected {
                Ok(Json(json!({"escrowed": true})))
            } else {
                Err(Error::Conflict)
            };
        }
        let ciphertext = age::encrypt(&recipient, body.key.as_bytes())
            .map_err(|_| Error::Storage)?;
        put(db, "library_key_escrow", &encode(&ciphertext))?;
        put(db, "library_key_escrow_id", &expected)?;
        Ok(Json(json!({"escrowed": true})))
    })
}

async fn run_backup(State(store): State<Store>, headers: HeaderMap) -> Reply {
    store.transaction(|db| auth(db, &headers, true))?;
    if store
        .backup_running
        .compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
        .is_err()
    {
        return Err(Error::Busy);
    }
    let task = nonce();
    let worker = store.clone();
    tokio::task::spawn_blocking(move || {
        let _flag = BackupFlag(worker.backup_running.clone());
        let _ = backup::run(&worker, true);
    });
    Ok(Json(json!({"task":task,"queued":true})))
}
