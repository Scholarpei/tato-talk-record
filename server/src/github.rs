use crate::{backup::Manifest, store::checksum};
use reqwest::StatusCode;
use reqwest::blocking::{Client, RequestBuilder};
use serde_json::{Value, json};
use std::{env, error::Error, fs, io::Write, path::{Path, PathBuf}, time::Duration};

fn write_atomic(path: &Path, bytes: &[u8]) -> Result<(), Box<dyn Error>> {
    let temp: PathBuf = path.with_extension(format!("{}.tmp", crate::store::nonce()));
    let mut file = fs::File::create(&temp)?;
    file.write_all(bytes)?;
    file.sync_all()?;
    fs::rename(&temp, path)?;
    Ok(())
}

struct Releases {
    client: Client,
    endpoint: String,
    upload: String,
    token: String,
}

impl Releases {
    fn new(repo: &str) -> Result<Self, Box<dyn Error>> {
        let segments: Vec<_> = repo.split('/').collect();
        if segments.len() != 2
            || segments.iter().any(|s| {
                s.is_empty()
                    || s.contains("..")
                    || !s
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b'.'))
            })
        {
            return Err("invalid backup repository".into());
        }
        let token = fs::read_to_string(env::var("TATO_GITHUB_TOKEN_FILE")?)?
            .trim()
            .to_owned();
        let client = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .timeout(Duration::from_secs(180))
            .user_agent("tato-record-backup")
            .build()?;
        Ok(Self {
            client,
            endpoint: format!("https://api.github.com/repos/{repo}"),
            upload: format!("https://uploads.github.com/repos/{repo}"),
            token,
        })
    }

    fn read(&self, request: RequestBuilder) -> Result<Value, Box<dyn Error>> {
        let response = request
            .bearer_auth(&self.token)
            .header("Accept", "application/vnd.github+json")
            .send()?
            .error_for_status()?;
        Ok(response.json()?)
    }

    fn verify_private(&self) -> Result<(), Box<dyn Error>> {
        let repo = self.read(self.client.get(&self.endpoint))?;
        if repo["private"] != true || repo["visibility"] != "private" {
            return Err("backup requires a private repository".into());
        }
        Ok(())
    }

    fn find_draft(&self, tag: &str) -> Result<Option<Value>, Box<dyn Error>> {
        for page in 1..=10 {
            let releases = self.read(
                self.client
                    .get(format!("{}/releases", self.endpoint))
                    .query(&[("per_page", "100"), ("page", &page.to_string())]),
            )?;
            let rows = releases.as_array().cloned().unwrap_or_default();
            if rows.is_empty() {
                break;
            }
            for release in rows {
                if release["tag_name"] == tag && release["draft"] == true {
                    return Ok(Some(release));
                }
            }
        }
        Ok(None)
    }

    fn send(&self, dir: &Path, m: &Manifest) -> Result<u64, Box<dyn Error>> {
        self.verify_private()?;
        let tag = format!("tato-snapshot-{}", m.id);
        let url = format!("{}/releases", self.endpoint);
        let state = dir.join("upload.json");
        let draft = if state.exists() {
            match serde_json::from_slice::<Value>(&fs::read(&state)?) {
                Ok(previous) => {
                    let id = previous["id"].as_u64().ok_or("missing release id")?;
                    self.read(self.client.get(format!("{url}/{id}")))?
                }
                Err(_) => {
                    let _ = fs::remove_file(&state);
                    match self.find_draft(&tag)? {
                        Some(release) => {
                            write_atomic(
                                &state,
                                &serde_json::to_vec(&json!({"id":release["id"]}))?,
                            )?;
                            release
                        }
                        None => {
                            let release = self.read(self.client.post(&url).json(&json!({
                                "tag_name":tag,"name":tag,"draft":true,"make_latest":"false"
                            })))?;
                            write_atomic(&state, &serde_json::to_vec(&json!({"id":release["id"]}))?)?;
                            release
                        }
                    }
                }
            }
        } else {
            let release = self.read(self.client.post(&url).json(&json!({
                "tag_name":tag,"name":tag,"draft":true,"make_latest":"false"
            })))?;
            write_atomic(&state, &serde_json::to_vec(&json!({"id":release["id"]}))?)?;
            release
        };
        let id = draft["id"].as_u64().ok_or("missing draft id")?;
        if draft["tag_name"] != tag {
            return Err("mismatched draft".into());
        }
        let mut assets: Vec<_> = m.parts.iter().map(|p| p.name.as_str()).collect();
        assets.push("manifest.json");
        for name in assets {
            let data = fs::read(dir.join(name))?;
            let size = data.len() as u64;
            let digest = format!("sha256:{}", checksum(&data));
            let existing = draft["assets"]
                .as_array()
                .and_then(|entries| entries.iter().find(|e| e["name"] == name));
            let asset = if let Some(existing) = existing {
                let stale = existing["state"] != "uploaded"
                    || existing["size"] != size
                    || existing["digest"] != digest;
                if !stale {
                    existing.clone()
                } else {
                    if draft["draft"] != true {
                        return Err("incomplete published backup".into());
                    }
                    if let Some(asset_id) = existing["id"].as_u64() {
                        self.client
                            .delete(format!("{}/releases/{id}/assets/{asset_id}", self.endpoint))
                            .bearer_auth(&self.token)
                            .send()?
                            .error_for_status()?;
                    }
                    let upload = format!("{}/releases/{id}/assets", self.upload);
                    self.read(
                        self.client
                            .post(upload)
                            .query(&[("name", name)])
                            .header("Content-Type", "application/octet-stream")
                            .body(data),
                    )?
                }
            } else {
                if draft["draft"] != true {
                    return Err("incomplete published backup".into());
                }
                let upload = format!("{}/releases/{id}/assets", self.upload);
                self.read(
                    self.client
                        .post(upload)
                        .query(&[("name", name)])
                        .header("Content-Type", "application/octet-stream")
                        .body(data),
                )?
            };
            if asset["state"] != "uploaded" || asset["size"] != size || asset["digest"] != digest {
                return Err("remote size or digest mismatch".into());
            }
        }
        self.verify_private()?;
        if draft["draft"] == true {
            self.read(
                self.client
                    .patch(format!("{url}/{id}"))
                    .json(&json!({"draft":false,"make_latest":"false"})),
            )?;
        }
        Ok(id)
    }
}

pub fn publish(repo: &str, dir: &Path, m: &Manifest) -> Result<(), Box<dyn Error>> {
    let api = Releases::new(repo)?;
    let id = api.send(dir, m)?;
    write_atomic(
        &dir.join("published.json"),
        &serde_json::to_vec(&json!({"repo":repo,"id":id}))?,
    )?;
    Ok(())
}

/// Only releases with a local successful upload receipt can be expired.
pub fn expire(dir: &Path, m: &Manifest) -> Result<(), Box<dyn Error>> {
    let receipt = dir.join("published.json");
    if !receipt.exists() {
        return Ok(());
    }
    let data: Value = serde_json::from_slice(&fs::read(&receipt)?)?;
    let repo = env::var("TATO_GITHUB_REPO")?;
    if data["repo"] != repo {
        return Err("backup repository changed".into());
    }
    let id = data["id"].as_u64().ok_or("missing release id")?;
    let api = Releases::new(&repo)?;
    api.verify_private()?;
    let url = format!("{}/releases/{id}", api.endpoint);
    let response = api
        .client
        .get(&url)
        .bearer_auth(&api.token)
        .send()?;
    if response.status() == StatusCode::NOT_FOUND {
        fs::remove_file(receipt)?;
        return Ok(());
    }
    let info: Value = response.error_for_status()?.json()?;
    if info["tag_name"] != format!("tato-snapshot-{}", m.id) {
        return Err("retention tag mismatch".into());
    }
    api.client
        .delete(url)
        .bearer_auth(&api.token)
        .send()?
        .error_for_status()?;
    fs::remove_file(receipt)?;
    Ok(())
}
