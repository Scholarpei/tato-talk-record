use crate::{backup::Manifest, store::checksum};
use reqwest::blocking::{Client, RequestBuilder};
use serde_json::{Value, json};
use std::{env, error::Error, fs, path::Path, time::Duration};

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

    fn send(&self, dir: &Path, m: &Manifest) -> Result<u64, Box<dyn Error>> {
        self.verify_private()?;
        let tag = format!("tato-snapshot-{}", m.id);
        let url = format!("{}/releases", self.endpoint);
        let state = dir.join("upload.json");
        let draft = if state.exists() {
            let previous: Value = serde_json::from_slice(&fs::read(&state)?)?;
            let id = previous["id"].as_u64().ok_or("missing release id")?;
            self.read(self.client.get(format!("{url}/{id}")))?
        } else {
            let release = self.read(self.client.post(&url).json(&json!({
                "tag_name":tag,"name":tag,"draft":true,"make_latest":"false"
            })))?;
            fs::write(&state, serde_json::to_vec(&json!({"id":release["id"]}))?)?;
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
                existing.clone()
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
    fs::write(
        dir.join("published.json"),
        serde_json::to_vec(&json!({"repo":repo,"id":id}))?,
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
    let info = api.read(api.client.get(&url))?;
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
