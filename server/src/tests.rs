use super::*;
use crate::store::{
    Envelope, Error, MAX_DEVICE_BYTES, Store, append, head, library_key_id, nonce, value,
};
use axum::{
    Router,
    body::{Body, to_bytes},
    http::Request,
};
use serde_json::{Value, json};
use tower::ServiceExt;

async fn call(app: &Router, method: &str, path: &str, token: &str, body: Value) -> (u16, Value) {
    let request = Request::builder()
        .method(method)
        .uri(path)
        .header("Authorization", format!("Bearer {token}"))
        .header("Content-Type", "application/json")
        .body(Body::from(body.to_string()))
        .unwrap();
    let result = app.clone().oneshot(request).await.unwrap();
    let status = result.status().as_u16();
    let data = to_bytes(result.into_body(), 10_000_000).await.unwrap();
    (status, serde_json::from_slice(&data).unwrap_or(Value::Null))
}

#[tokio::test]
async fn authenticated_idempotent_sync_and_revocation() {
    let tmp = tempfile::tempdir().unwrap();
    let db = Store::open(tmp.path()).unwrap();
    let app = api::router(db.clone());
    let pair = json!({"device":"phone","name":"测试设备","code":db.pair_code(true).unwrap(),"key_id":"e".repeat(64)});
    let (status, first) = call(&app, "POST", "/v1/devices/pair", "", pair.clone()).await;
    assert_eq!(status, 200);
    assert_eq!(
        call(&app, "POST", "/v1/devices/pair", "", pair).await.0,
        401
    );
    let token = first["token"].as_str().unwrap();
    let generation = first["generation"].as_str().unwrap();
    let laptop = json!({"device":"desktop","name":"desktop","code":db.pair_code(false).unwrap(),"key_id":"e".repeat(64)});
    let (_, second) = call(&app, "POST", "/v1/devices/pair", "", laptop).await;
    let other = second["token"].as_str().unwrap();
    let op = json!({"id":"one","kind":"catalog","blob":nonce()});
    let body = json!({"generation":generation,"records":[op]});
    for _ in 0..2 {
        let (s, r) = call(&app, "POST", "/v1/operations", token, body.clone()).await;
        assert_eq!(s, 200);
        assert_eq!(r["receipts"][0]["seq"], 1);
    }
    let conflict = json!({"generation":generation,"records":[{"id":"two","kind":"user","blob":nonce()},
        {"id":"one","kind":"user","blob":nonce()}]});
    assert_eq!(
        call(&app, "POST", "/v1/operations", other, conflict)
            .await
            .0,
        409
    );
    let query = format!("/v1/changes?after=0&generation={generation}");
    let (_, received) = call(&app, "GET", &query, other, Value::Null).await;
    assert_eq!(received["head"], 1);
    assert_eq!(received["records"][0]["id"], "one");
    assert_eq!(
        call(
            &app,
            "GET",
            "/v1/changes?after=0&generation=stale",
            token,
            Value::Null
        )
        .await
        .0,
        409
    );
    let claim = json!({"scope":"a","start":0,"end":50});
    let (code, lease) = call(&app, "POST", "/v1/index-leases", token, claim.clone()).await;
    assert_eq!(code, 200);
    assert_eq!(
        call(&app, "POST", "/v1/index-leases", other, claim.clone())
            .await
            .0,
        429
    );
    let release = json!({"scope":"a","start":0,"end":50,"previous":lease["lease"],"release":true});
    assert_eq!(
        call(&app, "POST", "/v1/index-leases", token, release)
            .await
            .0,
        200
    );
    assert_eq!(
        call(&app, "POST", "/v1/index-leases", other, claim).await.0,
        200
    );
    assert_eq!(
        call(&app, "DELETE", "/v1/devices/phone", other, Value::Null)
            .await
            .0,
        401
    );
    assert_eq!(
        call(&app, "DELETE", "/v1/devices/desktop", token, Value::Null)
            .await
            .0,
        200
    );
    assert_eq!(
        call(&app, "GET", "/v1/status", other, Value::Null).await.0,
        401
    );
    assert_eq!(
        call(&app, "GET", "/v1/status", token, Value::Null).await.0,
        200
    );
}

#[tokio::test]
async fn non_admin_pairing_cannot_replace_an_existing_device() {
    let tmp = tempfile::tempdir().unwrap();
    let db = Store::open(tmp.path()).unwrap();
    let app = api::router(db.clone());
    let admin = json!({"device":"phone","name":"admin","code":db.pair_code(true).unwrap(),
        "key_id":"e".repeat(64)});
    let (status, _) = call(&app, "POST", "/v1/devices/pair", "", admin).await;
    assert_eq!(status, 200);
    let takeover = json!({"device":"phone","name":"attacker","code":db.pair_code(false).unwrap(),
        "key_id":"e".repeat(64)});
    let (status, _) = call(&app, "POST", "/v1/devices/pair", "", takeover).await;
    assert_eq!(status, 409);
}

#[tokio::test]
async fn per_device_quota_isolates_a_runaway_device() {
    let tmp = tempfile::tempdir().unwrap();
    let db = Store::open(&tmp.path()).unwrap();
    let app = api::router(db.clone());
    let pair = |device: &str, admin: bool| {
        json!({"device":device,"name":device,"code":db.pair_code(admin).unwrap(),
            "key_id":"e".repeat(64)})
    };
    let (_, phone) = call(&app, "POST", "/v1/devices/pair", "", pair("phone", true)).await;
    let (_, desktop) = call(&app, "POST", "/v1/devices/pair", "", pair("desktop", false)).await;
    let phone_token = phone["token"].as_str().unwrap();
    let desktop_token = desktop["token"].as_str().unwrap();
    let generation = phone["generation"].as_str().unwrap();
    db.database
        .lock()
        .unwrap()
        .execute(
            "UPDATE devices SET bytes=?1 WHERE id='phone'",
            [MAX_DEVICE_BYTES],
        )
        .unwrap();
    let body = |id: &str| {
        json!({"generation":generation,"records":[{"id":id,"kind":"catalog","blob":nonce()}]})
    };
    let (status, _) =
        call(&app, "POST", "/v1/operations", phone_token, body("phone-blocked")).await;
    assert_eq!(status, 507);
    let (status, _) =
        call(&app, "POST", "/v1/operations", desktop_token, body("desktop-ok")).await;
    assert_eq!(status, 200);
    let conn = db.database.lock().unwrap();
    let phone_bytes: i64 = conn
        .query_row("SELECT bytes FROM devices WHERE id='phone'", [], |r| r.get(0))
        .unwrap();
    assert_eq!(phone_bytes, MAX_DEVICE_BYTES);
    let desktop_bytes: i64 = conn
        .query_row("SELECT bytes FROM devices WHERE id='desktop'", [], |r| r.get(0))
        .unwrap();
    assert!(desktop_bytes > 0);
}

#[test]
fn append_rejects_poison_and_deduplicates_by_digest() {
    let tmp = tempfile::tempdir().unwrap();
    let db = Store::open(tmp.path()).unwrap();
    let poison = Envelope {
        id: "poison".into(),
        kind: "user".into(),
        blob: "A".repeat(36),
        seq: 0,
        digest: String::new(),
    };
    assert!(matches!(
        db.transaction(|conn| append(conn, &poison, "phone")),
        Err(Error::Invalid)
    ));
    let first = Envelope {
        id: "one".into(),
        kind: "catalog".into(),
        blob: nonce(),
        seq: 0,
        digest: "a".repeat(64),
    };
    assert_eq!(db.transaction(|conn| append(conn, &first, "phone")).unwrap(), 1);
    // A retry after a restore may be re-encrypted with a fresh IV. The digest
    // identifies the same plaintext and must be accepted idempotently.
    let retry = Envelope {
        blob: nonce(),
        ..first.clone()
    };
    assert_eq!(db.transaction(|conn| append(conn, &retry, "phone")).unwrap(), 1);
    let conflict = Envelope {
        id: "one".into(),
        kind: "catalog".into(),
        blob: nonce(),
        seq: 0,
        digest: "b".repeat(64),
    };
    assert!(matches!(
        db.transaction(|conn| append(conn, &conflict, "phone")),
        Err(Error::Conflict)
    ));
}

#[test]
fn encrypted_restore_checks_identity_sequence_and_full_baseline() {
    use age::secrecy::ExposeSecret;
    let tmp = tempfile::tempdir().unwrap();
    let db = Store::open(&tmp.path().join("live")).unwrap();
    let key = age::x25519::Identity::generate();
    let identity = tmp.path().join("test.agekey");
    std::fs::write(&identity, key.to_string().expose_secret()).unwrap();
    let insert = |id: &str, kind: &str| {
        let record = Envelope {
            id: id.to_string(),
            kind: kind.to_string(),
            blob: nonce(),
            seq: 0,
            digest: String::new(),
        };
        db.transaction(|conn| append(conn, &record, "phone"))
            .unwrap();
    };
    insert("clip1", "catalog");
    insert("watch1", "user");
    let (root, base) = backup::export(&db, &key.to_public(), true).unwrap();
    store::put(&db.database.lock().unwrap(), "base", &base.id).unwrap();
    insert("clip2", "catalog");
    insert("watch2", "user");
    let (dir, day) = backup::export(&db, &key.to_public(), false).unwrap();
    assert_eq!(day.after, 2);
    assert_eq!(day.head, 4);
    assert!(root.exists());
    let output = tmp.path().join("restore");
    backup::restore(&output, &dir, &identity).unwrap();
    let restored = Store::open(&output).unwrap();
    let old = db.database.lock().unwrap();
    let fresh = restored.database.lock().unwrap();
    assert_eq!(head(&fresh).unwrap(), 4);
    assert_eq!(
        store::page(&old, 0, 4, 8).unwrap(),
        store::page(&fresh, 0, 4, 8).unwrap()
    );
    assert_ne!(
        value(&old, "generation").unwrap(),
        value(&fresh, "generation").unwrap()
    );
    assert!(backup::restore(&output, &dir, &identity).is_err());
    let wrong = tmp.path().join("broken");
    let other = tmp.path().join("wrong.agekey");
    std::fs::write(
        &other,
        age::x25519::Identity::generate()
            .to_string()
            .expose_secret(),
    )
    .unwrap();
    assert!(backup::restore(&wrong, &dir, &other).is_err());
    std::fs::write(dir.join(&day.parts[0].name), b"broken").unwrap();
    assert!(backup::restore(&wrong, &dir, &identity).is_err());
    assert!(!wrong.exists());
}

#[test]
fn retained_deltas_protect_their_base() {
    let mut list = Vec::new();
    for day in 0..25 {
        list.push(backup::Manifest {
            format: 1,
            id: format!("day-{day}"),
            generation: "gen".to_owned(),
            started: 1_800_000_000 + day * 86400,
            base: if day == 0 {
                None
            } else {
                Some("day-0".to_string())
            },
            head: 1,
            after: 0,
            weekly: false,
            monthly: false,
            parts: vec![],
            escrow: None,
        });
    }
    let keep = backup::retained(&list);
    assert_eq!(keep.len(), 15);
    assert!(keep.contains("day-0"));
    assert!(!keep.contains("day-1"));
}

#[test]
fn escrowed_library_key_is_restored_from_backup() {
    use age::secrecy::ExposeSecret;
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) {
            unsafe { std::env::remove_var("TATO_BACKUP_RECIPIENT") };
        }
    }
    let tmp = tempfile::tempdir().unwrap();
    let identity = age::x25519::Identity::generate();
    let identity_path = tmp.path().join("backup.agekey");
    std::fs::write(&identity_path, identity.to_string().expose_secret()).unwrap();
    // Only this test reads TATO_BACKUP_RECIPIENT; other backup tests pass the
    // recipient explicitly.
    unsafe { std::env::set_var("TATO_BACKUP_RECIPIENT", identity.to_public().to_string()) };
    let _reset = Reset;
    let db = Store::open(&tmp.path().join("live")).unwrap();
    let key = crate::store::encode(&rand::random::<[u8; 32]>());
    let pair = json!({"device":"phone","name":"admin","code":db.pair_code(true).unwrap(),
        "key_id":library_key_id(&key)});
    let app = api::router(db.clone());
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let (status, first) =
        runtime.block_on(call(&app, "POST", "/v1/devices/pair", "", pair));
    assert_eq!(status, 200);
    let token = first["token"].as_str().unwrap();
    let (status, _) =
        runtime.block_on(call(&app, "POST", "/v1/library-key", token, json!({"key":key})));
    assert_eq!(status, 200);
    let wrong = crate::store::encode(&rand::random::<[u8; 32]>());
    let (status, _) =
        runtime.block_on(call(&app, "POST", "/v1/library-key", token, json!({"key":wrong})));
    assert_eq!(status, 409);
    let (dir, manifest) = backup::export(&db, &identity.to_public(), true).unwrap();
    assert!(manifest.escrow.is_some());
    let output = tmp.path().join("restored");
    backup::restore(&output, &dir, &identity_path).unwrap();
    assert_eq!(std::fs::read_to_string(output.join("library.key")).unwrap(), key);
    let restored = Store::open(&output).unwrap();
    assert_eq!(
        value(&restored.database.lock().unwrap(), "key_id").unwrap(),
        library_key_id(&key)
    );
}
