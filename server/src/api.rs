use crate::{
    backup,
    store::{Envelope, Error, Store, append, checksum, head, nonce, page, put, value},
};
use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, Path, Query, State},
    http::{HeaderMap, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};

type Reply = Result<Json<Value>, Error>;

impl IntoResponse for Error {
    fn into_response(self) -> Response {
        let (code, message) = match self {
            Error::Auth => (StatusCode::UNAUTHORIZED, "authorization required"),
            Error::Invalid => (StatusCode::BAD_REQUEST, "invalid request"),
            Error::Conflict => (StatusCode::CONFLICT, "version or operation conflict"),
            Error::Busy => (StatusCode::TOO_MANY_REQUESTS, "busy"),
            Error::Storage => (StatusCode::INTERNAL_SERVER_ERROR, "storage unavailable"),
        };
        (code, Json(json!({ "error":message }))).into_response()
    }
}

pub fn router(store: Store) -> Router {
    Router::new()
        .route("/v1/devices/pair", post(pair))
        .route("/v1/devices", get(devices))
        .route("/v1/devices/{id}", delete(revoke))
        .route("/v1/snapshot", get(changes))
        .route("/v1/changes", get(changes))
        .route("/v1/operations", post(operations))
        .route("/v1/index-leases", post(lease))
        .route("/v1/status", get(status))
        .route("/v1/backups", post(run_backup))
        .layer(DefaultBodyLimit::max(5 * 1024 * 1024))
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
        let token = nonce();
        put(db, "key_id", &body.key_id)?;
        db.execute("DELETE FROM codes WHERE hash=?1", [hash])?;
        db.execute(
            "INSERT OR REPLACE INTO devices(id,name,hash,admin) VALUES(?1,?2,?3,?4)",
            params![body.device, body.name, checksum(token.as_bytes()), admin],
        )?;
        Ok(Json(
            json!({"generation":generation, "token":token,"admin":admin,
                "restoredFrom":restored_from,"restoredHead":value(db,"restored_head")?.parse::<i64>().unwrap_or(0)}),
        ))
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
            json!({"generation":query.generation,"head":through,"records":records}),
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
            "last_backup":value(db,"last_backup")?, "backup_status":value(db,"backup_status")?}),
        ))
    })
}

async fn run_backup(State(store): State<Store>, headers: HeaderMap) -> Reply {
    store.transaction(|db| auth(db, &headers, true))?;
    if store.backup_lock.try_lock().is_err() {
        return Err(Error::Busy);
    }
    let task = nonce();
    tokio::task::spawn_blocking(move || {
        let _ = backup::run(&store, true);
    });
    Ok(Json(json!({"task":task,"queued":true})))
}
