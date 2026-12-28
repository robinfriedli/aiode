use crate::config::Config;
use crate::media::MediaUnavailable;
use anyhow::{Context, Result, bail, ensure};
use chrono::Utc;
use reqwest::Client;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    fmt,
    path::{Component, Path, PathBuf},
    time::Instant,
};
use tokio::{fs, time};

const RATE_LIMIT_FALLBACK_SECONDS: i64 = 300;

/// Absolute UTC retry time, rather than a delay that would be restarted on each
/// observation of the same OnTheSpot diagnostic event.
#[derive(Debug)]
pub struct SpotifyRateLimited {
    pub retry_at: i64,
}

impl fmt::Display for SpotifyRateLimited {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "Spotify API rate limited until Unix timestamp {}",
            self.retry_at
        )
    }
}

impl std::error::Error for SpotifyRateLimited {}

#[derive(Debug, Deserialize)]
struct RateLimitState {
    host: Option<String>,
    retry_after: Option<u64>,
    last_event: Option<f64>,
}

impl RateLimitState {
    fn spotify_retry_at(&self, now: f64) -> Option<i64> {
        if !self
            .host
            .as_deref()?
            .eq_ignore_ascii_case("api.spotify.com")
        {
            return None;
        }
        let event = self.last_event?;
        let delay = self.retry_after?;
        if !event.is_finite() || event <= 0.0 || delay == 0 {
            return None;
        }
        // OnTheSpot caps its own `until` and `seconds_remaining`. Use the
        // original Retry-After and the timestamp of that event instead.
        let until = event + delay as f64;
        if !until.is_finite() || until <= now {
            return None;
        }
        // Round up and add a second of margin without capping the provider delay.
        let retry_at = (until.ceil() as i64).checked_add(1)?;
        chrono::DateTime::from_timestamp(retry_at, 0)?;
        Some(retry_at)
    }
}

fn is_rate_limit_error(message: &str) -> bool {
    let message = message.to_ascii_lowercase();
    message.contains("rate limit exceeded")
        || message.contains("rate limited")
        || message.contains("rate-limit exceeded")
        || message.contains("too many requests")
        || message.contains("quota_exceeded")
        || message.contains("http 429")
        || message.contains("429 client error")
}

#[derive(Debug, Deserialize)]
struct QueueItem {
    local_id: i64,
    item_service: String,
    item_type: String,
    item_id: String,
    item_status: String,
    #[serde(default)]
    file_path: String,
    #[serde(default)]
    error: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    artist: String,
    #[serde(default)]
    album: String,
}

impl QueueItem {
    fn download_error(&self) -> anyhow::Error {
        let error = anyhow::anyhow!("OnTheSpot reported {}: {}", self.item_status, self.error);
        if self.item_status == "Unavailable" {
            error.context(MediaUnavailable)
        } else {
            error
        }
    }
}

#[derive(Serialize, Deserialize)]
pub struct Download {
    pub track_id: String,
    pub container_path: String,
    pub path: PathBuf,
    pub local_id: i64,
    pub title: String,
    pub artist: String,
    pub album: String,
}

pub struct OnTheSpot<'a> {
    config: &'a Config,
    http: Client,
    root: PathBuf,
}

impl<'a> OnTheSpot<'a> {
    pub async fn new(config: &'a Config) -> Result<Self> {
        // A dedicated shared download directory, not a user's media library.
        fs::create_dir_all(&config.onthespot_host_root)
            .await
            .context("Creating OnTheSpot host download root")?;
        let root = fs::canonicalize(&config.onthespot_host_root).await?;
        let http = Client::builder()
            .timeout(std::time::Duration::from_secs(30))
            .connect_timeout(std::time::Duration::from_secs(10))
            .build()?;
        Ok(Self { config, http, root })
    }

    async fn queue(&self) -> Result<Vec<QueueItem>> {
        let url = self.config.onthespot_url.join("queue/downloads")?;

        for attempt in 1..=3 {
            let result = async {
                let response: Value = self
                    .http
                    .get(url.clone())
                    .send()
                    .await?
                    .error_for_status()?
                    .json()
                    .await?;

                Ok::<_, anyhow::Error>(response)
            }
            .await;

            match result {
                Ok(response) => return parse_queue(response),
                Err(e)
                    if attempt < 3
                        && e.downcast_ref::<reqwest::Error>().is_some_and(|e| {
                            e.is_connect()
                                || e.is_timeout()
                                || e.is_request()
                                || e.is_body()
                                || e.status().is_some_and(|status| status.is_server_error())
                        }) =>
                {
                    log::error!("OnTheSpot queue request failed (attempt {attempt}/3): {e:#}");
                    time::sleep(std::time::Duration::from_secs(attempt as u64)).await;
                }
                Err(e) => return Err(e),
            }
        }

        unreachable!()
    }

    async fn spotify_rate_limit(&self) -> Option<SpotifyRateLimited> {
        let result = async {
            let state: RateLimitState = self
                .http
                .get(self.config.onthespot_url.join("system/rate-limit")?)
                .timeout(std::time::Duration::from_secs(5))
                .send()
                .await?
                .error_for_status()?
                .json()
                .await?;
            Ok::<_, anyhow::Error>(state)
        }
        .await;
        match result {
            Ok(state) => state
                .spotify_retry_at(Utc::now().timestamp_millis() as f64 / 1000.0)
                .map(|retry_at| SpotifyRateLimited { retry_at }),
            Err(error) => {
                // Older OnTheSpot installations may lack this endpoint. Do not
                // make otherwise healthy downloads fail because of diagnostics.
                log::debug!("Could not read OnTheSpot rate-limit state: {error:#}");
                None
            }
        }
    }

    async fn check_spotify_rate_limit(&self) -> Result<()> {
        if let Some(limit) = self.spotify_rate_limit().await {
            return Err(limit.into());
        }
        Ok(())
    }

    async fn reported_download_error(&self, item: &QueueItem) -> anyhow::Error {
        if item.item_status == "Failed"
            && let Some(limit) = self.spotify_rate_limit().await
        {
            return limit.into();
        }

        if is_rate_limit_error(&item.error) {
            return SpotifyRateLimited {
                retry_at: Utc::now().timestamp() + RATE_LIMIT_FALLBACK_SECONDS,
            }
            .into();
        }

        item.download_error()
    }

    async fn enqueue(&self, track_id: &str) -> Result<()> {
        let url = format!("https://open.spotify.com/track/{track_id}");
        let accepted: bool = self
            .http
            .post(self.config.onthespot_url.join("query/url")?)
            .query(&[("q", &url)])
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        ensure!(accepted, "OnTheSpot rejected the track URL");
        Ok(())
    }

    async fn action(&self, local_id: i64, action: &str) -> Result<()> {
        let response: Value = self
            .http
            .post(self.config.onthespot_url.join("queue/downloads/action")?)
            .query(&[("lid", local_id.to_string()), ("action", action.to_owned())])
            .send()
            .await?
            .error_for_status()?
            .json()
            .await?;
        ensure!(
            response.get("success").and_then(Value::as_bool) == Some(true),
            "OnTheSpot queue action {action} failed for {local_id}"
        );
        Ok(())
    }

    pub async fn download(&self, track_id: &str) -> Result<Download> {
        let deadline = Instant::now() + self.config.download_timeout;
        let mut submitted = false;
        let mut retry_requested = false;
        let mut attempted_stale_cleanup = false;
        loop {
            if Instant::now() >= deadline {
                self.check_spotify_rate_limit().await?;
                bail!("OnTheSpot download timed out for {track_id}");
            }
            let mut matches: Vec<QueueItem> = self
                .queue()
                .await?
                .into_iter()
                .filter(|item| {
                    item.item_service == "spotify"
                        && item.item_type == "track"
                        && item.item_id == track_id
                })
                .collect();
            // Wait for an active duplicate before using a completed entry: the
            // provider may still be writing to the same track-specific path.
            matches.sort_by_key(|item| match item.item_status.as_str() {
                "Downloaded" | "Already Exists" => 1,
                "Failed" | "Cancelled" | "Unavailable" | "Deleted" => 2,
                _ => 0,
            });
            match matches.into_iter().next() {
                Some(item)
                    if matches!(item.item_status.as_str(), "Downloaded" | "Already Exists") =>
                {
                    let path = self.resolve_path(&item.file_path).await?;
                    if let Some(path) = path {
                        return Ok(Download {
                            track_id: track_id.to_owned(),
                            container_path: item.file_path,
                            path,
                            local_id: item.local_id,
                            title: item.name,
                            artist: item.artist,
                            album: item.album,
                        });
                    }
                    // The file was previously deleted, but the queue entry survived.
                    ensure!(
                        !attempted_stale_cleanup,
                        "OnTheSpot repeatedly returned a missing output file"
                    );
                    self.action(item.local_id, "delete").await?;
                    attempted_stale_cleanup = true;
                    submitted = false;
                }
                Some(item) if matches!(item.item_status.as_str(), "Failed" | "Cancelled") => {
                    if submitted || retry_requested {
                        return Err(self.reported_download_error(&item).await);
                    }
                    // Resume an earlier failed attempt instead of adding a second queue item.
                    // Check live diagnostics, not the error from a previous attempt.
                    self.check_spotify_rate_limit().await?;
                    self.action(item.local_id, "retry").await?;
                    retry_requested = true;
                    submitted = true;
                }
                Some(item) if matches!(item.item_status.as_str(), "Unavailable" | "Deleted") => {
                    return Err(item.download_error());
                }
                Some(_) => {
                    submitted = true;
                    self.check_spotify_rate_limit().await?;
                }
                None if !submitted => {
                    self.check_spotify_rate_limit().await?;
                    self.enqueue(track_id).await?;
                    submitted = true;
                }
                None => {
                    // The queue may temporarily not contain the item while it is parsed or retried.
                    self.check_spotify_rate_limit().await?;
                }
            }
            time::sleep(self.config.poll_interval).await;
        }
    }

    // Return None only for a missing file beneath our dedicated root. Never accept a
    // path outside the configured Docker mount, or follow a symlink outside the root.
    async fn resolve_path(&self, container_path: &str) -> Result<Option<PathBuf>> {
        ensure!(
            !container_path.is_empty(),
            "OnTheSpot returned an empty file path"
        );
        let relative = Path::new(container_path).strip_prefix(&self.config.onthespot_container_root)
            .context("OnTheSpot output is outside the dedicated download root; check its profile/configuration")?;
        ensure!(
            relative
                .components()
                .all(|part| matches!(part, Component::Normal(_)))
                && !relative.as_os_str().is_empty(),
            "Invalid OnTheSpot output path"
        );
        let path = self.root.join(relative);
        let path = match fs::canonicalize(&path).await {
            Ok(path) => path,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => return Err(e.into()),
        };
        ensure!(
            path.starts_with(&self.root),
            "OnTheSpot output escapes the dedicated download root"
        );
        ensure!(
            fs::metadata(&path).await?.is_file(),
            "OnTheSpot output is not a regular file"
        );
        Ok(Some(path))
    }

    pub async fn cleanup(&self, download: &Download) -> Result<()> {
        // A receipt can outlive its original queue entry (including a provider
        // restart or a retry on another worker). Validate the queue before touching
        // the shared staging path, not after deleting it.
        let queue = self.queue().await?;
        let matching_entry = cleanup_entry(&queue, download)?;
        let path = self.resolve_path(&download.container_path).await?;
        if let Some(canonical) = path {
            ensure!(
                matching_entry && canonical == download.path,
                "Refusing to delete an output file without its matching completed queue entry"
            );
            fs::remove_file(canonical).await?;
        }
        if matching_entry {
            self.action(download.local_id, "delete").await?;
        }
        Ok(())
    }
}

fn cleanup_entry(queue: &[QueueItem], download: &Download) -> Result<bool> {
    let same_track = |item: &QueueItem| {
        item.item_service == "spotify"
            && item.item_type == "track"
            && item.item_id == download.track_id
    };
    let completed =
        |item: &QueueItem| matches!(item.item_status.as_str(), "Downloaded" | "Already Exists");
    ensure!(
        !queue.iter().filter(|item| same_track(item)).any(|item| {
            !matches!(
                item.item_status.as_str(),
                "Downloaded"
                    | "Already Exists"
                    | "Failed"
                    | "Cancelled"
                    | "Unavailable"
                    | "Deleted"
            )
        }),
        "Refusing cleanup while OnTheSpot has an active download for this track"
    );
    Ok(queue.iter().any(|item| {
        same_track(item)
            && completed(item)
            && item.local_id == download.local_id
            && item.file_path == download.container_path
    }))
}

fn parse_queue(value: Value) -> Result<Vec<QueueItem>> {
    // FastAPI serializes dict_items as a list of [key, value] pairs; also accept
    // a dictionary or a direct item array for compatible API implementations.
    let entries: Vec<Value> = match value {
        Value::Object(map) => map.into_iter().map(|(_, value)| value).collect(),
        Value::Array(items) => items
            .into_iter()
            .map(|entry| match entry {
                Value::Array(mut pair) if pair.len() == 2 => pair.pop().unwrap(),
                other => other,
            })
            .collect(),
        _ => bail!("Unexpected OnTheSpot queue response"),
    };
    entries
        .into_iter()
        .map(|entry| serde_json::from_value(entry).context("Invalid OnTheSpot queue item"))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn spotify_cooldown_uses_uncapped_absolute_expiry() {
        let state: RateLimitState = serde_json::from_value(json!({
            "host": "api.spotify.com",
            "retry_after": 20004,
            "last_event": 1796667314.9141614,
            "until": 1796667374.9141614,
            "active": false,
            "seconds_remaining": 0
        }))
        .unwrap();
        let expiry = 1796687320;
        assert_eq!(state.spotify_retry_at(1796667400.0), Some(expiry));
        assert_eq!(state.spotify_retry_at(1796670000.0), Some(expiry));
        assert_eq!(state.spotify_retry_at(1796687320.0), None);
    }

    #[test]
    fn unrelated_empty_or_expired_diagnostics_do_not_defer() {
        for (host, retry_after, last_event) in [
            ("api.example.com", 300, 1000.0),
            ("api.spotify.com", 0, 1000.0),
            ("api.spotify.com", 60, 900.0),
            ("api.spotify.com", 300, 0.0),
        ] {
            let state = RateLimitState {
                host: Some(host.into()),
                retry_after: Some(retry_after),
                last_event: Some(last_event),
            };
            assert_eq!(state.spotify_retry_at(1000.0), None);
        }
        let empty: RateLimitState = serde_json::from_value(json!({})).unwrap();
        assert_eq!(empty.spotify_retry_at(1000.0), None);
    }

    #[test]
    fn only_unavailable_queue_status_is_terminal() {
        for (status, message, unavailable) in [
            (
                "Unavailable",
                "The service marked this item as unavailable.",
                true,
            ),
            ("Unavailable", "", true),
            (
                "Failed",
                "RuntimeError during download of: abc, see logs.",
                false,
            ),
            ("Failed", "Service unavailable", false),
            ("Deleted", "", false),
            ("Cancelled", "", false),
        ] {
            let item: QueueItem = serde_json::from_value(json!({
                "local_id": 42, "item_service": "spotify", "item_type": "track",
                "item_id": "abc", "item_status": status, "error": message
            }))
            .unwrap();
            assert_eq!(
                item.download_error().is::<MediaUnavailable>(),
                unavailable,
                "{status}"
            );
        }
    }

    #[test]
    fn recognizes_rate_limit_errors_without_matching_unavailable_tracks() {
        assert!(is_rate_limit_error(
            "Max retries (3) exhausted (Rate limit exceeded - please try again later or reduce concurrent downloads)"
        ));
        assert!(is_rate_limit_error("QUOTA_EXCEEDED"));
        assert!(!is_rate_limit_error("Track unavailable"));
        assert!(!is_rate_limit_error(
            "Failed to fetch metadata for track abc429def"
        ));
    }

    #[test]
    fn stale_receipts_cannot_authorize_cleanup() {
        let download = Download {
            track_id: "abc".into(),
            container_path: "/root/Music/a.mp3".into(),
            path: PathBuf::from("/root/Music/a.mp3"),
            local_id: 42,
            title: String::new(),
            artist: String::new(),
            album: String::new(),
        };
        let matching = json!({"local_id": 42, "item_service": "spotify", "item_type": "track", "item_id": "abc", "item_status": "Downloaded", "file_path": "/root/Music/a.mp3"});
        assert!(!cleanup_entry(&[], &download).unwrap());
        let mut unrelated = matching.clone();
        unrelated["item_id"] = json!("other");
        assert!(!cleanup_entry(&parse_queue(json!([unrelated])).unwrap(), &download).unwrap());
        let mut active = matching.clone();
        active["local_id"] = json!(43);
        active["item_status"] = json!("Downloading");
        assert!(
            cleanup_entry(
                &parse_queue(json!([matching.clone(), active])).unwrap(),
                &download,
            )
            .is_err()
        );
        assert!(cleanup_entry(&parse_queue(json!([matching])).unwrap(), &download).unwrap());
    }

    #[test]
    fn parses_queue_pairs() {
        let item = json!({"local_id": 42, "item_service": "spotify", "item_type": "track", "item_id": "abc", "item_status": "Downloaded", "file_path": "/root/Music/a.mp3"});
        let result = parse_queue(json!([[42, item]])).unwrap();
        assert_eq!(result[0].local_id, 42);
        assert_eq!(result[0].item_status, "Downloaded");
    }
}
