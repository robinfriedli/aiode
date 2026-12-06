use crate::config::Config;
use anyhow::{Context, Result, ensure};
use std::{fs::File, io::BufReader, time::Duration};
use tokio::task::JoinHandle;
use tokio_postgres::{Client, GenericClient, NoTls, Row};

// Reserve negative bigint advisory keys for transfer PKs. The two-int key
// space is separate; use distinct namespaces for media and collection identity.
const MEDIA_LOCK: i32 = 0x41494f53;
const COLLECTION_LOCK: i32 = 0x41494f47;

#[derive(Debug)]
pub enum Source {
    Spotify(String),
    YouTube(String),
}

impl Source {
    pub fn from_ids(spotify_id: Option<String>, youtube_id: Option<String>) -> Result<Self> {
        match (spotify_id, youtube_id) {
            (Some(id), None) if id.len() == 22 && id.bytes().all(|b| b.is_ascii_alphanumeric()) => {
                Ok(Self::Spotify(id))
            }
            (None, Some(id))
                if id.len() == 11
                    && id
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') =>
            {
                Ok(Self::YouTube(id))
            }
            _ => anyhow::bail!("Invalid transfer source IDs"),
        }
    }

    pub fn url(&self) -> String {
        match self {
            Self::Spotify(id) => format!("https://open.spotify.com/track/{id}"),
            Self::YouTube(id) => format!("https://www.youtube.com/watch?v={id}"),
        }
    }
}

pub struct Transfer {
    pub pk: i64,
    pub spotify_id: Option<String>,
    pub youtube_id: Option<String>,
    pub group_pk: Option<i64>,
    pub fail_count: i32,
    pub filebroker_pk: Option<i64>,
    pub result_already_exists: Option<bool>,
    media_lock_key: String,
    collection_lock_key: Option<String>,
}

impl From<Row> for Transfer {
    fn from(row: Row) -> Self {
        Self {
            pk: row.get("pk"),
            spotify_id: row.get("spotify_id"),
            youtube_id: row.get("youtube_id"),
            group_pk: row.get("fk_transfer_group"),
            fail_count: row.get("fail_count"),
            filebroker_pk: row.get("filebroker_pk"),
            result_already_exists: row.get("result_already_exists"),
            media_lock_key: row.get("media_lock_key"),
            collection_lock_key: row.get("collection_lock_key"),
        }
    }
}

pub struct TransferGroup {
    pub pk: i64,
    pub source_key: Option<String>,
    pub collection_title: Option<String>,
    pub collection_pk: Option<i64>,
}

pub async fn connect(
    config: &Config,
) -> Result<(Client, JoinHandle<Result<(), tokio_postgres::Error>>)> {
    let mut pg: tokio_postgres::Config = config
        .database_url
        .parse()
        .context("Invalid database URL")?;
    pg.keepalives(true)
        .keepalives_idle(Duration::from_secs(30))
        .keepalives_interval(Duration::from_secs(10))
        .keepalives_retries(3);
    if config.pg_enable_ssl {
        let mut roots = rustls::RootCertStore::empty();
        let native = rustls_native_certs::load_native_certs();
        for error in &native.errors {
            log::error!("Failed to load native certificate: {error}");
        }
        roots.add_parsable_certificates(native.certs);
        if let Some(path) = &config.pg_ssl_cert_path {
            let mut reader =
                BufReader::new(File::open(path).context("Opening PostgreSQL CA certificate")?);
            let certs = rustls_pemfile::certs(&mut reader).collect::<std::io::Result<Vec<_>>>()?;
            roots.add_parsable_certificates(certs);
        }
        let tls = tokio_postgres_rustls::MakeRustlsConnect::new(
            rustls::ClientConfig::builder()
                .with_root_certificates(roots)
                .with_no_client_auth(),
        );
        // Require TLS when enabled rather than allowing a plaintext downgrade.
        pg.ssl_mode(tokio_postgres::config::SslMode::Require);
        let (client, connection) = pg
            .connect(tls)
            .await
            .context("Connecting to PostgreSQL with TLS")?;
        Ok((client, tokio::spawn(connection)))
    } else {
        let (client, connection) = pg
            .connect(NoTls)
            .await
            .context("Connecting to PostgreSQL")?;
        Ok((client, tokio::spawn(connection)))
    }
}

/// Recover only tasks whose owner session no longer holds its advisory lock.
/// Row locks make recovery and claiming atomic; the advisory probe never waits.
pub async fn recover(client: &Client) -> Result<()> {
    let count = client
        .execute(
            "WITH candidates AS MATERIALIZED (
             SELECT pk FROM filebroker_transfer
             WHERE status = 'IN_PROGRESS'
             FOR UPDATE SKIP LOCKED
         )
         UPDATE filebroker_transfer t
         SET status = CASE WHEN t.fail_count = 0 THEN 'PENDING' ELSE 'FAILED_RETRY' END,
             locked_at = NULL, next_attempt_at = now()
         FROM candidates c
         WHERE t.pk = c.pk AND pg_try_advisory_xact_lock(-c.pk)",
            &[],
        )
        .await?;
    if count > 0 {
        log::info!("Recovered {count} interrupted transfers");
    }
    Ok(())
}

async fn try_identity_lock(client: &impl GenericClient, namespace: i32, key: &str) -> Result<bool> {
    Ok(client
        .query_one(
            "SELECT pg_try_advisory_lock($1, hashtext($2))",
            &[&namespace, &key],
        )
        .await?
        .get(0))
}

async fn release_identity_lock(
    client: &impl GenericClient,
    namespace: i32,
    key: &str,
) -> Result<()> {
    let released: bool = client
        .query_one(
            "SELECT pg_advisory_unlock($1, hashtext($2))",
            &[&namespace, &key],
        )
        .await?
        .get(0);
    ensure!(released, "Transfer identity lock was not held");
    Ok(())
}

async fn try_task_lock(client: &impl GenericClient, pk: i64) -> Result<bool> {
    Ok(client
        .query_one("SELECT pg_try_advisory_lock(-$1::bigint)", &[&pk])
        .await?
        .get(0))
}

async fn release_task_lock(client: &impl GenericClient, pk: i64) -> Result<()> {
    let released: bool = client
        .query_one("SELECT pg_advisory_unlock(-$1::bigint)", &[&pk])
        .await?
        .get(0);
    ensure!(released, "Transfer {pk} lock was not held");
    Ok(())
}

/// Hold all three session locks until the terminal/retry status is committed.
/// Never block on an identity lock while holding the queue row lock.
async fn try_claim_locks(client: &impl GenericClient, task: &Transfer) -> Result<bool> {
    if !try_task_lock(client, task.pk).await? {
        return Ok(false);
    }
    if !try_identity_lock(client, MEDIA_LOCK, &task.media_lock_key).await? {
        release_task_lock(client, task.pk).await?;
        return Ok(false);
    }
    if let Some(key) = task.collection_lock_key.as_deref()
        && !try_identity_lock(client, COLLECTION_LOCK, key).await?
    {
        release_identity_lock(client, MEDIA_LOCK, &task.media_lock_key).await?;
        release_task_lock(client, task.pk).await?;
        return Ok(false);
    }
    Ok(true)
}

pub async fn release_claim_locks(client: &Client, task: &Transfer) -> Result<()> {
    if let Some(key) = task.collection_lock_key.as_deref() {
        release_identity_lock(client, COLLECTION_LOCK, key).await?;
    }
    release_identity_lock(client, MEDIA_LOCK, &task.media_lock_key).await?;
    release_task_lock(client, task.pk).await
}

pub async fn claim(client: &mut Client) -> Result<Option<Transfer>> {
    // A busy source must not prevent other eligible transfers from being claimed.
    let mut skipped: Vec<i64> = Vec::new();
    loop {
        let transaction = client.transaction().await?;
        let row = transaction
            .query_opt(
                "
                SELECT t.pk,
                       t.spotify_id,
                       t.youtube_id,
                       t.fk_transfer_group,
                       t.fail_count,
                       t.filebroker_pk,
                       t.result_already_exists,
                       COALESCE('spotify:' || t.spotify_id, 'youtube:' || t.youtube_id,
                                'invalid:' || t.pk::text) AS media_lock_key,
                       CASE WHEN g.pk IS NOT NULL THEN COALESCE(g.source_key, 'group:' || g.pk::text) END AS collection_lock_key
                FROM filebroker_transfer t
                LEFT JOIN filebroker_transfer_group g
                    ON g.pk = t.fk_transfer_group
                WHERE t.status IN ('PENDING', 'FAILED_RETRY')
                  AND t.locked_at IS NULL
                  AND NOT (t.pk = ANY($1::bigint[]))
                  AND (t.next_attempt_at IS NULL OR t.next_attempt_at <= now())
                  AND NOT EXISTS (
                      SELECT 1
                      FROM filebroker_transfer_group older
                      JOIN filebroker_transfer pending ON pending.fk_transfer_group = older.pk
                      WHERE older.source_key = g.source_key
                        AND older.pk < g.pk
                        AND pending.status IN ('PENDING', 'FAILED_RETRY', 'IN_PROGRESS')
                  )
                  AND NOT EXISTS (
                      SELECT 1
                      FROM filebroker_transfer preceding
                      WHERE preceding.fk_transfer_group = t.fk_transfer_group
                        AND preceding.pk < t.pk
                        AND preceding.status IN (
                            'PENDING', 'FAILED_RETRY', 'IN_PROGRESS'
                        )
                  )
                ORDER BY
                    CASE
                        WHEN g.pk IS NOT NULL
                            THEN COALESCE(g.last_claimed_at, g.creation_timestamp)
                        ELSE COALESCE(t.next_attempt_at, t.creation_timestamp)
                    END,
                    t.pk
                LIMIT 1
                FOR UPDATE OF t SKIP LOCKED
                ",
                &[&skipped],
            )
            .await?;
        let Some(row) = row else {
            transaction.commit().await?;
            return Ok(None);
        };
        let transfer = Transfer::from(row);
        if !try_claim_locks(&transaction, &transfer).await? {
            transaction.rollback().await?;
            skipped.push(transfer.pk);
            continue;
        }
        transaction.execute("UPDATE filebroker_transfer SET status = 'IN_PROGRESS', locked_at = now(), next_attempt_at = NULL WHERE pk = $1", &[&transfer.pk]).await?;
        if let Some(group_pk) = transfer.group_pk {
            transaction
                .execute(
                    "UPDATE filebroker_transfer_group SET last_claimed_at = now() WHERE pk = $1",
                    &[&group_pk],
                )
                .await?;
        }
        transaction.commit().await?;
        return Ok(Some(transfer));
    }
}

pub async fn mapped_post(client: &Client, source: &Source) -> Result<Option<i64>> {
    let row = match source {
        Source::Spotify(id) => {
            client
                .query_opt(
                    "SELECT filebroker_pk FROM spotify_redirect_index WHERE spotify_id = $1",
                    &[id],
                )
                .await?
        }
        Source::YouTube(id) => {
            client
                .query_opt(
                    "SELECT filebroker_pk FROM youtube_redirect_index WHERE youtube_id = $1",
                    &[id],
                )
                .await?
        }
    };
    Ok(row.and_then(|row| row.get::<_, Option<i64>>(0)))
}

pub async fn save_mapping(
    client: &impl GenericClient,
    source: &Source,
    post_pk: i64,
) -> Result<()> {
    match source {
        Source::Spotify(id) => {
            let count = client.execute(
                "INSERT INTO spotify_redirect_index (spotify_id, filebroker_pk, last_updated, last_used, fk_spotify_item_kind)
                 SELECT $1, $2, CURRENT_DATE, CURRENT_DATE, pk FROM spotify_item_kind WHERE unique_id = 'TRACK'
                 ON CONFLICT (spotify_id) DO UPDATE SET filebroker_pk = EXCLUDED.filebroker_pk,
                     last_updated = CURRENT_DATE, last_used = CURRENT_DATE",
                &[id, &post_pk],
            ).await?;
            ensure!(count == 1, "Spotify TRACK lookup row is missing");
        }
        Source::YouTube(id) => {
            client
                .execute(
                    "INSERT INTO youtube_redirect_index (youtube_id, filebroker_pk) VALUES ($1, $2)
                 ON CONFLICT (youtube_id) DO UPDATE SET filebroker_pk = EXCLUDED.filebroker_pk",
                    &[id, &post_pk],
                )
                .await?;
        }
    }
    Ok(())
}

pub async fn group(client: &Client, pk: i64) -> Result<TransferGroup> {
    let row = client.query_one("SELECT pk, source_key, collection_title, collection_pk FROM filebroker_transfer_group WHERE pk = $1", &[&pk]).await?;
    Ok(TransferGroup {
        pk: row.get(0),
        source_key: row.get(1),
        collection_title: row.get(2),
        collection_pk: row.get(3),
    })
}

pub async fn save_collection(client: &Client, group_pk: i64, collection_pk: i64) -> Result<()> {
    let updated = client
        .execute(
            "UPDATE filebroker_transfer_group SET collection_pk = $2 WHERE pk = $1",
            &[&group_pk, &collection_pk],
        )
        .await?;
    ensure!(
        updated == 1,
        "Transfer group collection changed unexpectedly"
    );
    Ok(())
}

pub struct CollectionSnapshot {
    pub posts: Vec<i64>,
    pub contains_spotify: bool,
}

/// Return the complete ordered snapshot only when the current transfer is the last
/// unresolved item and every other item succeeded. Failed snapshots never overwrite
/// an existing collection. The current item's result is saved before this call.
pub async fn collection_snapshot(
    client: &Client,
    group_pk: i64,
    current_pk: i64,
) -> Result<Option<CollectionSnapshot>> {
    // Avoid loading every group item after each download. Only the final task
    // needs to materialize the complete snapshot.
    let blocked: bool = client
        .query_one(
            "SELECT EXISTS (SELECT 1 FROM filebroker_transfer
                        WHERE fk_transfer_group = $1 AND pk <> $2
                          AND status NOT IN ('COMPLETED', 'ALREADY_EXISTS'))",
            &[&group_pk, &current_pk],
        )
        .await?
        .get(0);
    if blocked {
        return Ok(None);
    }
    let rows = client
        .query(
            "SELECT pk, status, filebroker_pk, spotify_id IS NOT NULL FROM filebroker_transfer
         WHERE fk_transfer_group = $1 ORDER BY pk",
            &[&group_pk],
        )
        .await?;
    resolved_snapshot(
        rows.into_iter()
            .map(|row| (row.get(0), row.get(1), row.get(2), row.get(3))),
        current_pk,
    )
}

fn resolved_snapshot(
    rows: impl IntoIterator<Item = (i64, String, Option<i64>, bool)>,
    current_pk: i64,
) -> Result<Option<CollectionSnapshot>> {
    let mut posts = Vec::new();
    let mut contains_spotify = false;
    for (pk, status, post_pk, spotify) in rows {
        if pk != current_pk && !matches!(status.as_str(), "COMPLETED" | "ALREADY_EXISTS") {
            return Ok(None);
        }
        posts.push(post_pk.context("Resolved collection item has no post PK")?);
        contains_spotify |= spotify;
    }
    ensure!(!posts.is_empty(), "Empty collection snapshot");
    Ok(Some(CollectionSnapshot {
        posts,
        contains_spotify,
    }))
}

/// Successful groups retain the global source-to-collection association. Use the
/// newest association even if the latest submission came from another guild.
pub async fn latest_collection(client: &Client, source_key: &str) -> Result<Option<(i64, i64)>> {
    let row = client
        .query_opt(
            "SELECT pk, collection_pk FROM filebroker_transfer_group
         WHERE source_key = $1 AND collection_pk IS NOT NULL ORDER BY pk DESC LIMIT 1",
            &[&source_key],
        )
        .await?;
    Ok(row.map(|row| (row.get(0), row.get(1))))
}

pub async fn complete(client: &Client, pk: i64, already_exists: bool) -> Result<()> {
    let status = if already_exists {
        "ALREADY_EXISTS"
    } else {
        "COMPLETED"
    };
    let updated = client.execute("UPDATE filebroker_transfer SET status = $2, locked_at = NULL, next_attempt_at = NULL WHERE pk = $1 AND status = 'IN_PROGRESS'", &[&pk, &status]).await?;
    ensure!(updated == 1, "Transfer {pk} is no longer in progress");
    Ok(())
}

pub async fn fail(
    client: &Client,
    task: &Transfer,
    max_attempts: i32,
    retry_base_seconds: i64,
    retry_max_seconds: i64,
) -> Result<()> {
    let failures = task.fail_count.saturating_add(1);
    let delay = retry_base_seconds
        .saturating_mul(2_i64.saturating_pow((failures - 1).clamp(0, 30) as u32))
        .min(retry_max_seconds);

    let updated = client
        .execute(
            "
        UPDATE filebroker_transfer
        SET fail_count = $2::integer,
            locked_at = NULL,
            status = CASE WHEN
                $2::integer >= $3::integer THEN 'FAILED'
                ELSE 'FAILED_RETRY'
            END,
            next_attempt_at = CASE WHEN
                $2::integer >= $3::integer THEN NULL
                ELSE now() + $4::bigint * interval '1 second'
            END
        WHERE pk = $1 AND status = 'IN_PROGRESS'",
            &[&task.pk, &failures, &max_attempts, &delay],
        )
        .await?;

    ensure!(
        updated == 1,
        "Transfer {} is no longer in progress",
        task.pk
    );
    if failures >= max_attempts {
        log::warn!(
            "Transfer #{} permanently failed after {failures} attempts",
            task.pk
        );
    } else {
        log::warn!(
            "Transfer #{} scheduled for retry in {delay} seconds (attempt {failures}/{max_attempts} failed)",
            task.pk
        );
    }
    Ok(())
}

pub async fn save_transfer_result(
    client: &impl GenericClient,
    transfer_pk: i64,
    post_pk: i64,
    title: Option<&str>,
    already_exists: bool,
) -> Result<()> {
    let updated = client
        .execute(
            "UPDATE filebroker_transfer
         SET filebroker_pk = $2,
             source_title = COALESCE(source_title, $3::varchar),
             result_already_exists = $4
         WHERE pk = $1 AND status = 'IN_PROGRESS'",
            &[&transfer_pk, &post_pk, &title, &already_exists],
        )
        .await?;

    ensure!(
        updated == 1,
        "Transfer {transfer_pk} is no longer in progress"
    );

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    // Run only against a disposable PostgreSQL database. Uses real independent
    // sessions and a private schema, not mocks of advisory lock semantics.
    #[tokio::test]
    #[ignore = "requires TRANSFER_TEST_DATABASE_URL for a disposable PostgreSQL database"]
    async fn concurrent_claims_and_recovery() -> Result<()> {
        let url = std::env::var("TRANSFER_TEST_DATABASE_URL")?;
        let (mut a, a_connection) = tokio_postgres::connect(&url, NoTls).await?;
        let a_connection = tokio::spawn(a_connection);
        let (mut b, b_connection) = tokio_postgres::connect(&url, NoTls).await?;
        let b_connection = tokio::spawn(b_connection);
        let pid: i32 = a.query_one("SELECT pg_backend_pid()", &[]).await?.get(0);
        let schema = format!("transfer_worker_test_{pid}");
        a.batch_execute(&format!(
            "CREATE SCHEMA {schema}; SET search_path TO {schema}"
        ))
        .await?;
        b.batch_execute(&format!("SET search_path TO {schema}"))
            .await?;
        a.batch_execute(
            "CREATE TABLE filebroker_transfer_group (
                 pk bigint PRIMARY KEY, source_key text,
                 creation_timestamp timestamptz DEFAULT now(), last_claimed_at timestamptz
             );
             CREATE TABLE filebroker_transfer (
                 pk bigint PRIMARY KEY, spotify_id text, youtube_id text,
                 fk_transfer_group bigint, fail_count integer DEFAULT 0,
                 filebroker_pk bigint, result_already_exists boolean,
                 status text DEFAULT 'PENDING', locked_at timestamptz,
                 next_attempt_at timestamptz, creation_timestamp timestamptz DEFAULT now()
             );
             INSERT INTO filebroker_transfer_group (pk, source_key) VALUES
                 (1, 'spotify:playlist:test'), (2, 'spotify:playlist:test');
             INSERT INTO filebroker_transfer (pk, spotify_id, fk_transfer_group) VALUES
                 (1, 'aaaaaaaaaaaaaaaaaaaaaa', NULL),
                 (2, 'aaaaaaaaaaaaaaaaaaaaaa', NULL),
                 (3, 'bbbbbbbbbbbbbbbbbbbbbb', 1),
                 (4, 'cccccccccccccccccccccc', 1),
                 (5, 'dddddddddddddddddddddd', 1),
                 (6, 'eeeeeeeeeeeeeeeeeeeeee', 2)",
        )
        .await?;

        let first = claim(&mut a).await?.context("Missing first claim")?;
        assert_eq!(first.pk, 1);
        // The duplicate of A's source is skipped, not concurrently downloaded.
        let second = claim(&mut b).await?.context("Missing concurrent claim")?;
        assert_eq!(second.pk, 3);
        // No other session should recover either active claim, even when its
        // diagnostic locked_at timestamp is old.
        let (mut c, c_connection) = tokio_postgres::connect(&url, NoTls).await?;
        let c_connection = tokio::spawn(c_connection);
        c.batch_execute(&format!("SET search_path TO {schema}"))
            .await?;
        c.execute("UPDATE filebroker_transfer SET locked_at = now() - interval '1 day' WHERE status = 'IN_PROGRESS'", &[]).await?;
        recover(&c).await?;
        let active: i64 = c
            .query_one(
                "SELECT count(*) FROM filebroker_transfer WHERE status = 'IN_PROGRESS'",
                &[],
            )
            .await?
            .get(0);
        assert_eq!(active, 2);
        // Row 2 shares A's source; row 4 is behind B in its group.
        assert!(claim(&mut c).await?.is_none());

        // Closing A's session releases its advisory locks without a timestamp
        // timeout or retry increment. B remains active throughout recovery.
        drop(a);
        a_connection.await??;
        // Wait for the server backend to actually release the session locks.
        // No fixed timing assumption about backend termination.
        let recovered = tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                recover(&c).await?;
                let status: String = c
                    .query_one("SELECT status FROM filebroker_transfer WHERE pk = 1", &[])
                    .await?
                    .get(0);
                if status == "PENDING" {
                    break Ok::<_, anyhow::Error>(());
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await?;
        recovered?;
        // Recovery sets next_attempt_at to now, so an older pending duplicate
        // could otherwise legitimately be scheduled before the recovered task.
        c.execute("UPDATE filebroker_transfer SET next_attempt_at = now() + interval '1 hour' WHERE pk = 2", &[]).await?;
        let retried = claim(&mut c)
            .await?
            .context("Abandoned claim not recovered")?;
        assert_eq!(retried.pk, 1);
        assert_eq!(retried.fail_count, 0);
        complete(&c, retried.pk, false).await?;
        release_claim_locks(&c, &retried).await?;
        complete(&b, second.pk, false).await?;
        release_claim_locks(&b, &second).await?;
        c.execute(
            "UPDATE filebroker_transfer SET next_attempt_at = NULL WHERE pk = 2",
            &[],
        )
        .await?;
        let duplicate = claim(&mut c)
            .await?
            .context("Duplicate source should now be eligible")?;
        assert_eq!(duplicate.pk, 2);
        let next = claim(&mut b)
            .await?
            .context("Next group item should now be eligible")?;
        assert_eq!(next.pk, 4);
        complete(&c, duplicate.pk, true).await?;
        release_claim_locks(&c, &duplicate).await?;
        // A retry must block later items/groups without blocking unrelated work.
        fail(&b, &next, 2, 60, 60).await?;
        recover(&c).await?;
        let (status, failures, delayed): (String, i32, bool) = {
            let row = c
                .query_one(
                    "SELECT status, fail_count, next_attempt_at > now()
                 FROM filebroker_transfer WHERE pk = 4",
                    &[],
                )
                .await?;
            (row.get(0), row.get(1), row.get(2))
        };
        assert_eq!(
            (status.as_str(), failures, delayed),
            ("FAILED_RETRY", 1, true)
        );
        assert!(claim(&mut c).await?.is_none());
        // Even after backoff expires, ownership is retained until unlock.
        c.execute(
            "UPDATE filebroker_transfer SET next_attempt_at = now() WHERE pk = 4",
            &[],
        )
        .await?;
        assert!(claim(&mut c).await?.is_none());
        release_claim_locks(&b, &next).await?;
        let retry = claim(&mut b).await?.context("Retry not eligible")?;
        assert_eq!(retry.pk, 4);
        assert_eq!(retry.fail_count, 1);
        // Interrupt a retry; recovery must not increment its count or mark it PENDING.
        drop(b);
        b_connection.await??;
        tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                recover(&c).await?;
                let status: String = c
                    .query_one("SELECT status FROM filebroker_transfer WHERE pk = 4", &[])
                    .await?
                    .get(0);
                if status == "FAILED_RETRY" {
                    break Ok::<_, anyhow::Error>(());
                }
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        })
        .await??;
        let recovered_retry = claim(&mut c)
            .await?
            .context("Interrupted retry not recovered")?;
        assert_eq!(recovered_retry.pk, 4);
        assert_eq!(recovered_retry.fail_count, 1);
        fail(&c, &recovered_retry, 2, 60, 60).await?;
        release_claim_locks(&c, &recovered_retry).await?;
        recover(&c).await?;
        let row = c.query_one(
            "SELECT status, fail_count, next_attempt_at IS NULL FROM filebroker_transfer WHERE pk = 4", &[],
        ).await?;
        assert_eq!(row.get::<_, String>(0), "FAILED");
        assert_eq!(row.get::<_, i32>(1), 2);
        assert!(row.get::<_, bool>(2));
        let next_item = claim(&mut c)
            .await?
            .context("Next item blocked by terminal failure")?;
        assert_eq!(next_item.pk, 5);
        complete(&c, next_item.pk, false).await?;
        release_claim_locks(&c, &next_item).await?;
        let later = claim(&mut c)
            .await?
            .context("Later group blocked by terminal failure")?;
        assert_eq!(later.pk, 6);
        complete(&c, later.pk, false).await?;
        release_claim_locks(&c, &later).await?;
        c.batch_execute(&format!("DROP SCHEMA {schema} CASCADE"))
            .await?;
        drop(c);
        c_connection.await??;
        Ok(())
    }

    #[test]
    fn snapshot_preserves_source_order_not_post_order() {
        let snapshot = resolved_snapshot(
            [
                (1, "ALREADY_EXISTS".into(), Some(90), true),
                (2, "COMPLETED".into(), Some(12), false),
                (3, "IN_PROGRESS".into(), Some(90), true),
            ],
            3,
        )
        .unwrap()
        .unwrap();
        assert_eq!(snapshot.posts, [90, 12, 90]);
        assert!(snapshot.contains_spotify);
    }

    #[test]
    fn incomplete_or_failed_snapshot_cannot_overwrite_collection() {
        for status in ["PENDING", "FAILED_RETRY", "FAILED"] {
            let snapshot = resolved_snapshot(
                [
                    (1, "IN_PROGRESS".into(), Some(90), true),
                    (2, status.into(), None, true),
                ],
                1,
            )
            .unwrap();
            assert!(snapshot.is_none());
        }
    }
}
