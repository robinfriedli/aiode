use crate::config::Config;
use anyhow::{Context, Result, ensure};
use serde_json::Value;
use std::{
    collections::HashSet,
    path::{Path, PathBuf},
};
use tokio::{fs, process::Command, time};

/// Typed error context for provider responses that rule out an automatic retry.
#[derive(Debug)]
pub struct MediaUnavailable;

impl std::fmt::Display for MediaUnavailable {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Source media unavailable")
    }
}

#[derive(Default)]
pub struct Metadata {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub genre: Option<String>,
    pub cover: bool,
}

pub async fn probe(config: &Config, path: &Path) -> Result<Metadata> {
    let output = time::timeout(
        std::time::Duration::from_secs(60),
        Command::new(&config.ffprobe)
            .kill_on_drop(true)
            .args([
                "-v",
                "error",
                "-show_format",
                "-show_streams",
                "-of",
                "json",
            ])
            .arg(path)
            .output(),
    )
    .await
    .context("ffprobe timed out")??;
    ensure!(
        output.status.success(),
        "ffprobe failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let document: Value = serde_json::from_slice(&output.stdout)?;
    let streams = document["streams"]
        .as_array()
        .context("Missing ffprobe streams")?;
    ensure!(
        streams.iter().any(|stream| stream["codec_type"] == "audio"),
        "Downloaded file has no audio stream"
    );
    let cover = streams
        .iter()
        .any(|stream| stream["disposition"]["attached_pic"].as_i64() == Some(1));
    let tag = |name: &str| -> Option<String> {
        // MP4/ID3/Vorbis use different capitalization for the same field.
        let candidates = std::iter::once(&document["format"]["tags"]).chain(
            streams
                .iter()
                .filter(|stream| stream["codec_type"] == "audio")
                .map(|stream| &stream["tags"]),
        );
        for candidate in candidates {
            if let Some(tags) = candidate.as_object()
                && let Some(value) = tags
                    .iter()
                    .find(|(key, _)| key.eq_ignore_ascii_case(name))
                    .and_then(|(_, value)| value.as_str())
                && !value.trim().is_empty()
            {
                return Some(value.trim().to_owned());
            }
        }
        None
    };
    Ok(Metadata {
        title: tag("title"),
        artist: tag("artist"),
        album: tag("album"),
        genre: tag("genre"),
        cover,
    })
}

pub async fn download_youtube(config: &Config, task_dir: &Path, url: &str) -> Result<PathBuf> {
    fs::create_dir_all(task_dir).await?;
    let root = fs::canonicalize(task_dir).await?;
    let marker = root.join("completed-path.txt");
    // Keep the finished download on upload/DB failure so a retry can reuse exactly
    // the same bytes (including embedded metadata), also enabling upload dedup.
    if let Ok(path) = fs::read_to_string(&marker).await
        && let Ok(path) = validate_output(&root, path.trim()).await
    {
        return Ok(path);
    }
    let mut command = Command::new(&config.yt_dlp);
    if let Some(path) = &config.yt_dlp_cookies {
        command.arg("--cookies").arg(path);
    }
    let output = time::timeout(
        config.download_timeout,
        command
            .kill_on_drop(true)
            .args([
                "--ignore-config",
                "--no-playlist",
                // Filtering skips the download with exit code 0. Print the status
                // before filtering so we can distinguish a skip from a missing path.
                "--print",
                "pre_process:live_status",
                "--match-filters",
                "live_status!=?is_live & live_status!=?is_upcoming & live_status!=?post_live",
                "-t",
                "aac",
                "--audio-format",
                "m4a",
                "--embed-metadata",
                "--embed-thumbnail",
                "--no-progress",
                "--no-simulate",
                "--print",
                "after_move:filepath",
                "-o",
            ])
            .arg(root.join("%(id)s.%(ext)s"))
            .arg("--")
            .arg(url)
            .output(),
    )
    .await
    .context("yt-dlp timed out")??;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr);
        return Err(youtube_download_error(&stderr));
    }
    let stdout = String::from_utf8(output.stdout)?;
    let path = validate_output(&root, youtube_output_path(&stdout)?).await?;
    let marker_tmp = root.join("completed-path.tmp");
    fs::write(&marker_tmp, path.to_str().context("Non-UTF-8 output path")?).await?;
    fs::rename(marker_tmp, marker).await?;
    Ok(path)
}

fn youtube_output_path(stdout: &str) -> Result<&str> {
    let mut lines = stdout.lines();
    if let Some(status @ ("is_live" | "is_upcoming" | "post_live")) = lines.next() {
        return Err(
            anyhow::anyhow!("YouTube livestreams are unsupported ({status})")
                .context(MediaUnavailable),
        );
    }
    lines
        .next_back()
        .context("yt-dlp did not report its final path")
}

fn youtube_download_error(stderr: &str) -> anyhow::Error {
    let error = anyhow::anyhow!("yt-dlp failed: {stderr}");
    // yt-dlp may prefix transient errors with "Video unavailable." too.
    // Only classify known reasons on YouTube extractor error lines.
    let unavailable = stderr.lines().any(|line| {
        let Some((_, reason)) = line
            .strip_prefix("ERROR: [youtube] ")
            .and_then(|line| line.split_once(": "))
        else {
            return false;
        };
        let reason = reason.trim().trim_end_matches('.');
        let reason = reason.strip_prefix("Video unavailable. ").unwrap_or(reason);
        matches!(
            reason,
            "Video unavailable"
                | "This video is unavailable"
                | "This video is not available"
                | "This live stream recording is not available"
                | "This video is private"
                | "Private video"
                | "The uploader has not made this video available in your country"
        ) || reason.starts_with("Private video. Sign in")
            // Scheduled streams can fail extraction before the match filter runs.
            || reason.starts_with("This live event will begin")
            || reason.starts_with("This video has been removed")
            || reason.starts_with("It was removed following a copyright removal request")
            || reason.starts_with("It was blocked due to the claimed content")
            || reason.contains("YouTube account associated with this video has been terminated")
    });
    if unavailable {
        error.context(MediaUnavailable)
    } else {
        error
    }
}

async fn validate_output(root: &Path, output: &str) -> Result<PathBuf> {
    let path = fs::canonicalize(output).await?;
    ensure!(
        path.starts_with(root) && fs::metadata(&path).await?.is_file(),
        "Invalid yt-dlp output path"
    );
    Ok(path)
}

pub fn split_tags(value: Option<&str>, separator: &str) -> Vec<String> {
    let mut seen = HashSet::new();
    value
        .into_iter()
        .flat_map(|value| {
            value.split(if separator.trim() == ";" {
                ";"
            } else {
                separator
            })
        })
        .map(|name| name.split_whitespace().collect::<Vec<_>>().join(" "))
        .filter(|name| !name.is_empty() && name.len() <= 50 && seen.insert(name.to_lowercase()))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn filtered_livestreams_are_terminal() {
        for status in ["is_live", "is_upcoming", "post_live"] {
            let stdout = format!("{status}\n");
            let error = youtube_output_path(&stdout).unwrap_err();
            assert!(error.is::<MediaUnavailable>());
            assert!(format!("{error:#}").contains(status));
        }
    }

    #[test]
    fn ordinary_videos_and_finished_recordings_require_a_final_path() {
        for status in ["not_live", "was_live", "NA"] {
            let stdout = format!("{status}\r\n/work/1/video.m4a\r\n");
            assert_eq!(youtube_output_path(&stdout).unwrap(), "/work/1/video.m4a");
            assert!(
                !youtube_output_path(status)
                    .unwrap_err()
                    .is::<MediaUnavailable>()
            );
        }
    }

    #[test]
    fn known_youtube_availability_errors_are_terminal() {
        for reason in [
            "This video is unavailable",
            "This live event will begin in 2 hours.",
            "This live stream recording is not available.",
            "Video unavailable. This video is not available",
            "Video unavailable. This video is private",
            "Private video. Sign in if you've been granted access to this video",
            "Video unavailable. This video has been removed by the uploader",
            "This video has been removed for violating YouTube's Terms of Service",
            "Video unavailable. It was removed following a copyright removal request by SME",
            "Video unavailable. It was blocked due to the claimed content by Universal Music Group.",
            "Video unavailable. This video is no longer available because the YouTube account associated with this video has been terminated.",
            "Video unavailable. The YouTube account associated with this video has been terminated due to multiple third-party notifications of copyright infringement.",
            "The uploader has not made this video available in your country\nThis video is available in France.",
        ] {
            let stderr =
                format!("WARNING: unrelated warning\nERROR: [youtube] 5_E_y1AWAfc: {reason}\n");
            let error = youtube_download_error(&stderr);
            assert!(error.is::<MediaUnavailable>(), "{reason}");
            assert!(format!("{error:#}").contains(reason));
        }
    }

    #[test]
    fn other_youtube_errors_remain_retryable() {
        for stderr in [
            "ERROR: [youtube] 5_E_y1AWAfc: Video unavailable. Try again later",
            "ERROR: [youtube] 5_E_y1AWAfc: Sign in to confirm your age",
            "ERROR: [youtube] 5_E_y1AWAfc: HTTP Error 503: Service Unavailable",
            "ERROR: [youtube] 5_E_y1AWAfc: Requested format is not available",
            "WARNING: [youtube] 5_E_y1AWAfc: Video unavailable\nERROR: timed out",
        ] {
            assert!(
                !youtube_download_error(stderr).is::<MediaUnavailable>(),
                "{stderr}"
            );
        }
    }

    #[test]
    fn preserves_artist_names_and_splits_semicolons() {
        assert_eq!(
            split_tags(Some("AC/DC; Earth, Wind & Fire; AC/DC"), "; "),
            ["AC/DC", "Earth, Wind & Fire"]
        );
    }
}
