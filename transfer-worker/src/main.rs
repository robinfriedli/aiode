use anyhow::{Context, Result};
use config::Config;
use db::{Source, Transfer};
use filebroker::Filebroker;
use onthespot::{Download, OnTheSpot};
use std::{io::ErrorKind, path::Path};
use tokio::{fs, signal, time};
use tokio_postgres::Client;

mod config;
mod db;
mod filebroker;
mod media;
mod onthespot;

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<()> {
    let config = Config::load()?;
    setup_logger()?;
    let mut filebroker = Filebroker::new(&config)?;
    log::info!("Filebroker transfer worker started");

    tokio::select! {
        _ = supervise(&config, &mut filebroker) => Ok(()),
        result = shutdown_signal() => {
            result?;
            log::info!("Shutting down; any interrupted task will be recovered on restart");
            Ok(())
        }
    }
}

async fn supervise(config: &Config, filebroker: &mut Filebroker<'_>) {
    loop {
        let result = async {
            fs::create_dir_all(&config.work_dir).await?;
            let work_dir = fs::canonicalize(&config.work_dir).await?;
            let onthespot = OnTheSpot::new(config).await?;
            run_session(config, filebroker, &onthespot, &work_dir).await
        }
        .await;
        if let Err(e) = result {
            log::error!("Transfer worker session failed: {e:#}");
        }
        time::sleep(std::time::Duration::from_secs(10)).await;
    }
}

async fn run_session(
    config: &Config,
    filebroker: &mut Filebroker<'_>,
    onthespot: &OnTheSpot<'_>,
    work_dir: &Path,
) -> Result<()> {
    let (mut client, mut connection_task) =
        time::timeout(std::time::Duration::from_secs(15), db::connect(config))
            .await
            .context("PostgreSQL connection timed out")??;
    // Abort the active task if the session holding its locks disappears.
    let result = tokio::select! {
        biased;
        result = &mut connection_task => connection_closed(result),
        result = run(config, &mut client, filebroker, onthespot, work_dir) => result,
    };
    drop(client);
    if !connection_task.is_finished() {
        connection_task.abort();
        let _ = connection_task.await;
    }
    result
}

fn connection_closed(
    result: std::result::Result<
        std::result::Result<(), tokio_postgres::Error>,
        tokio::task::JoinError,
    >,
) -> Result<()> {
    result.context("PostgreSQL connection task failed")??;
    anyhow::bail!("PostgreSQL connection closed")
}

async fn run(
    config: &Config,
    client: &mut Client,
    filebroker: &mut Filebroker<'_>,
    onthespot: &OnTheSpot<'_>,
    work_dir: &Path,
) -> Result<()> {
    client
        .batch_execute(
            "SET statement_timeout = '30s'; SET lock_timeout = '10s';
         SET tcp_keepalives_idle = 30; SET tcp_keepalives_interval = 10;
         SET tcp_keepalives_count = 3",
        )
        .await?;
    loop {
        // Recover between tasks, including while polling an empty queue. Never
        // recover on the session that currently owns a task (locks are reentrant).
        db::recover(client).await?;
        // Authentication failures are infrastructure failures, not track failures.
        filebroker.ensure_login().await?;
        let Some(task) = db::claim(client).await? else {
            time::sleep(config.poll_interval).await;
            continue;
        };
        log::info!("Processing transfer #{}", task.pk);
        match execute(config, client, filebroker, onthespot, work_dir, &task).await {
            Ok(already_exists) => {
                db::complete(client, task.pk, already_exists).await?;
                log::info!(
                    "Transfer #{} completed{}",
                    task.pk,
                    if already_exists {
                        " (already exists)"
                    } else {
                        ""
                    }
                );
            }
            Err(error) if error.downcast_ref::<tokio_postgres::Error>().is_some() => {
                return Err(
                    error.context(format!("Database failure processing transfer #{}", task.pk))
                );
            }
            Err(error) => {
                log::error!("Transfer #{} failed: {error:#}", task.pk);
                db::fail(
                    client,
                    &task,
                    config.max_attempts,
                    config.retry_base_seconds,
                    config.retry_max_seconds,
                )
                .await?;
            }
        }
        // If status persistence fails, the whole session is dropped instead;
        // recovery in another session can then safely reclaim the task.
        db::release_claim_locks(client, &task).await?;
    }
}

async fn execute(
    config: &Config,
    client: &mut Client,
    filebroker: &mut Filebroker<'_>,
    onthespot: &OnTheSpot<'_>,
    work_dir: &Path,
    task: &Transfer,
) -> Result<bool> {
    let source = Source::from_ids(task.spotify_id.clone(), task.youtube_id.clone())?;
    let task_dir = work_dir.join(task.pk.to_string());
    // Prefer the historical result of this very transfer on a retry. A later
    // playback redirect must not silently replace an already resolved item.
    let mut mapped_post = None;
    let mut prior_result = None;
    let mut reused_prior_result = false;
    if let Some(pk) = task.filebroker_pk {
        mapped_post = filebroker.preferred_mapped_post(pk).await?;
        if mapped_post.is_some() {
            prior_result = task.result_already_exists;
            reused_prior_result = true;
        }
    }
    if mapped_post.is_none()
        && let Some(pk) = db::mapped_post(client, &source).await?
    {
        mapped_post = filebroker.preferred_mapped_post(pk).await?;
    }
    // Reassert a currently indexed preferred Spotify post when recording a new
    // transfer result. A stale playback invalidation must not clear a mapping
    // that this transfer has just validated. Do not overwrite newer mappings
    // with historical task results on a retry.
    let write_mapping =
        mapped_post.is_none() || (matches!(&source, Source::Spotify(_)) && !reused_prior_result);
    let (post, already_exists, title) = if let Some(post) = mapped_post {
        (post, prior_result.unwrap_or(true), None)
    } else {
        let url = source.url();
        let (post, already_exists, title) = match &source {
            Source::Spotify(id) => {
                let download = onthespot.download(id).await?;
                // Save a cleanup receipt before uploading. A crash after committing
                // the mapping is recoverable without acquiring the media again.
                fs::create_dir_all(&task_dir).await?;
                let receipt = task_dir.join("onthespot-download.json");
                let temp_receipt = task_dir.join("onthespot-download.tmp");
                fs::write(&temp_receipt, serde_json::to_vec(&download)?).await?;
                fs::rename(&temp_receipt, &receipt).await?;
                let mut metadata = media::probe(config, &download.path).await?;
                if metadata.title.is_none()
                    || metadata.artist.is_none()
                    || metadata.album.is_none()
                    || !metadata.cover
                {
                    log::warn!(
                        "Spotify transfer #{} has incomplete embedded metadata; check the active OnTheSpot profile",
                        task.pk
                    );
                }
                if metadata.title.is_none() {
                    metadata.title = nonblank(&download.title);
                }
                if metadata.artist.is_none() {
                    metadata.artist = nonblank(&download.artist);
                }
                if metadata.album.is_none() {
                    metadata.album = nonblank(&download.album);
                }
                let (post, already_exists) = filebroker
                    .upload(&download.path, &url, &metadata, true)
                    .await?;
                (post, already_exists, metadata.title)
            }
            Source::YouTube(_) => {
                let path = media::download_youtube(config, &task_dir, &url).await?;
                let metadata = media::probe(config, &path).await?;
                if !metadata.cover {
                    log::warn!(
                        "No attached picture detected for YouTube transfer #{}",
                        task.pk
                    );
                }
                let (post, already_exists) =
                    filebroker.upload(&path, &url, &metadata, false).await?;
                (post, already_exists, metadata.title)
            }
        };
        (post, already_exists, title)
    };

    let title = title
        .as_deref()
        .or(post.title.as_deref())
        .map(|title| title.chars().take(300).collect::<String>());
    if write_mapping {
        let transaction = client.transaction().await?;
        db::save_mapping(&transaction, &source, post.pk).await?;
        db::save_transfer_result(
            &transaction,
            task.pk,
            post.pk,
            title.as_deref(),
            already_exists,
        )
        .await?;
        transaction.commit().await?;
    } else {
        db::save_transfer_result(client, task.pk, post.pk, title.as_deref(), already_exists)
            .await?;
    }

    // Delete media only after the resulting post and mapping are recorded.
    match &source {
        Source::Spotify(id) => cleanup_spotify_download(onthespot, &task_dir, id).await,
        Source::YouTube(_) => cleanup_task_dir(&task_dir).await,
    }

    if let Some(group_pk) = task.group_pk {
        let group = db::group(client, group_pk).await?;
        if let Some(source_key) = group.source_key.as_deref() {
            // Do not mutate a previously synchronized collection until the entire
            // new snapshot is ready. Preserve the order of transfer PKs.
            if let Some(snapshot) = db::collection_snapshot(client, group_pk, task.pk).await? {
                let previous = db::latest_collection(client, source_key).await?;
                if previous.is_some_and(|(pk, _)| pk > group_pk) {
                    // A later submission already synchronized this source (e.g. an
                    // older submission committed late). Do not roll it back.
                    let (_, collection_pk) = previous.unwrap();
                    db::save_collection(client, group_pk, collection_pk).await?;
                } else {
                    let title = group
                        .collection_title
                        .as_deref()
                        .context("Missing collection title")?;
                    let existing_pk = previous.map(|(_, pk)| pk);
                    let collection_pk = filebroker
                        .sync_collection(
                            existing_pk,
                            title,
                            &snapshot.posts,
                            snapshot.contains_spotify,
                        )
                        .await?;
                    db::save_collection(client, group_pk, collection_pk).await?;
                }
            }
        } else if group.collection_pk.is_some() || group.collection_title.is_some() {
            // Groups created before source identity was stored retain their original
            // append behavior; their historical source cannot be inferred safely.
            let tag_pks = post.music_tag_pks();
            if let Some(collection_pk) = group.collection_pk {
                filebroker
                    .append_collection(collection_pk, post.pk, &tag_pks)
                    .await?;
            } else if let Some(title) = group.collection_title {
                let collection_pk = filebroker
                    .create_collection(&title, &[post.pk], &tag_pks)
                    .await?;
                db::save_collection(client, group.pk, collection_pk).await?;
            }
        }
    }

    Ok(already_exists)
}

async fn cleanup_spotify_download(onthespot: &OnTheSpot<'_>, task_dir: &Path, track_id: &str) {
    let receipt = task_dir.join("onthespot-download.json");
    let bytes = match fs::read(&receipt).await {
        Ok(bytes) => bytes,
        Err(e) if e.kind() == ErrorKind::NotFound => return,
        Err(e) => {
            log::error!("Failed to read OnTheSpot cleanup receipt: {e}");
            return;
        }
    };
    let result = async {
        let download: Download = serde_json::from_slice(&bytes)?;
        anyhow::ensure!(
            download.track_id == track_id,
            "Cleanup receipt refers to a different track"
        );
        onthespot.cleanup(&download).await
    }
    .await;
    match result {
        Ok(()) => cleanup_task_dir(task_dir).await,
        Err(e) => log::error!(
            "Media transferred but OnTheSpot cleanup failed; receipt retained at {}: {e:#}",
            receipt.display()
        ),
    }
}

fn nonblank(value: &str) -> Option<String> {
    (!value.trim().is_empty()).then(|| value.trim().to_owned())
}

async fn cleanup_task_dir(path: &Path) {
    if let Err(e) = fs::remove_dir_all(path).await
        && e.kind() != std::io::ErrorKind::NotFound
    {
        log::error!("Failed to clean transfer work directory: {e}");
    }
}

async fn shutdown_signal() -> Result<()> {
    #[cfg(unix)]
    {
        let mut terminate = signal::unix::signal(signal::unix::SignalKind::terminate())?;
        tokio::select! {
            result = signal::ctrl_c() => result?,
            _ = terminate.recv() => {},
        }
    }
    #[cfg(not(unix))]
    signal::ctrl_c().await?;
    Ok(())
}

fn setup_logger() -> Result<()> {
    std::fs::create_dir_all("logs")?;
    let logging_level = if cfg!(debug_assertions) {
        log::LevelFilter::Debug
    } else {
        log::LevelFilter::Info
    };
    fern::Dispatch::new()
        .format(|out, message, record| {
            out.finish(format_args!(
                "[{}]{}[{}] {}",
                record.level(),
                chrono::Local::now().format("[%Y-%m-%d %H:%M:%S]"),
                record.target(),
                message
            ))
        })
        .level(log::LevelFilter::Info)
        .level_for("transfer_worker", logging_level)
        .chain(std::io::stdout())
        .chain(fern::DateBased::new("logs/", "logs_%Y-%m-%d.log"))
        .apply()?;
    Ok(())
}
