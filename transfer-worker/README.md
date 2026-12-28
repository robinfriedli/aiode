# Aiode filebroker transfer worker

The transfer worker is a standalone Rust service that processes Spotify track
and YouTube video transfers submitted by aiode. It uploads audio to filebroker,
records playback redirects in aiode's database, and synchronizes collections
for playlist and album submissions. Multiple workers can process the same
queue concurrently; each worker executes one transfer at a time.

## Requirements

- Aiode with the transfer-related Liquibase migrations applied to PostgreSQL.
- A reachable filebroker API, a writable broker, and an existing group for
  read-only sharing. The worker account must be allowed to grant group access.
- An authenticated OnTheSpot installation exposing the `fastapi-dev` API for
  Spotify transfers, with a dedicated download directory accessible to the worker.
- Rust (edition 2024), yt-dlp, FFmpeg and ffprobe. Install a JavaScript runtime
  supported by yt-dlp (such as Deno) if required for YouTube extraction.

The worker accesses aiode's database directly via `tokio-postgres`; it does not
need access to filebroker's database. PostgreSQL connections must retain session
identity (do not use a transaction-pooling proxy).

## Configuration

Copy `.env.secret.example` to `.env.secret` and set the database URL, filebroker
credentials, destination broker PK and sharing group PK. Use the same filebroker
account as aiode. Restrict access to the secret file. Non-secret defaults are in
`.env`; override them in `.env.local`. Both override files are gitignored.
Configuration precedence is process environment, `.env.local`, `.env.secret`,
then `.env`. Invalid configuration prevents startup.

| Variable | Purpose / default |
| --- | --- |
| `TRANSFER_DATABASE_URL` | Aiode PostgreSQL connection string (required) |
| `TRANSFER_PG_ENABLE_SSL` | Require PostgreSQL TLS (`false`) |
| `TRANSFER_PG_SSL_CERT_PATH` | Optional additional CA certificate |
| `TRANSFER_FILEBROKER_API_URL` | `https://filebroker.io/api/` |
| `TRANSFER_FILEBROKER_USERNAME`, `TRANSFER_FILEBROKER_PASSWORD` | Filebroker login (required) |
| `TRANSFER_FILEBROKER_BROKER_PK`, `TRANSFER_FILEBROKER_GROUP_PK` | Destination broker and sharing group (required) |
| `TRANSFER_ONTHESPOT_URL` | `http://127.0.0.1:6767` |
| `TRANSFER_ONTHESPOT_CONTAINER_ROOT` | `/root/Music/OnTheSpot/aiode-transfer` |
| `TRANSFER_ONTHESPOT_HOST_ROOT` | `/data/onthespot/Music/aiode-transfer` |
| `TRANSFER_WORK_DIR` | Local work and receipt directory (`./work`) |
| `TRANSFER_YT_DLP_COOKIES` | Optional path to a private, writable Netscape cookie file used for all YouTube downloads. Leave unset for anonymous downloads. |
| `TRANSFER_YT_DLP`, `TRANSFER_FFPROBE` | Executable paths (`yt-dlp`, `ffprobe`) |
| `TRANSFER_POLL_SECONDS` | Queue polling interval (`5`) |
| `TRANSFER_DOWNLOAD_TIMEOUT_SECONDS` | Download timeout (`900`) |
| `TRANSFER_HTTP_TIMEOUT_SECONDS` | Filebroker HTTP timeout (`300`) |
| `TRANSFER_MAX_ATTEMPTS` | Maximum failed attempts per media transfer or collection synchronization (`5`) |
| `TRANSFER_RETRY_BASE_SECONDS`, `TRANSFER_RETRY_MAX_SECONDS` | Initial and maximum retry backoff (`60`, `3600`) |
| `TRANSFER_CREATE_ARTIST_TAGS`, `TRANSFER_CREATE_GENRE_TAGS` | Enable Spotify metadata tags (both `true`) |
| `TRANSFER_METADATA_SEPARATOR` | Embedded multi-value metadata separator (`; `) |

### OnTheSpot

Reserve an OnTheSpot queue and staging directory for transfers. Do not point the
worker at a permanent media library: successful transfers delete staged files.
Both processes must have read/write access to the same downloaded files. The
worker maps the path returned by OnTheSpot relative to the configured container
root onto the host root. For a native installation, set both roots to the same
absolute directory. On Windows, use forward slashes in dotenv paths.

For example, with a Docker bind mount
`/data/onthespot/Music:/root/Music/OnTheSpot`, the default roots match the following
OnTheSpot settings (merge this fragment into the existing configuration):

```json
{
  "audio_download_path": "/root/Music/OnTheSpot/aiode-transfer",
  "track_path_formatter": "Tracks/{service_id}",
  "use_playlist_path": false,
  "raw_media_download": false,
  "cache_metadata_in_queue": true,
  "metadata_separator": "; ",
  "embed_name": true,
  "embed_artist": true,
  "embed_album": true,
  "embed_albumartist": true,
  "embed_cover": true,
  "embed_genre": true,
  "fetch_genre_metadata": true,
  "save_album_cover": false,
  "save_lrc_file": false
}
```

The active download profile must not override the staging path or disable
metadata embedding. Track IDs in the path formatter prevent filename collisions.
Restrict the OnTheSpot API to trusted clients. No separate Spotify Web API
credentials are needed by the transfer worker.

### Tags and access

New Spotify posts receive `music`, plus artist and genre tags when metadata is
available and the respective features are enabled. Configure the `artist` and
`genre` categories in filebroker. Newly created genre tags are placed beneath
`music`; existing tag categories and hierarchies are not changed. Spotify may
omit genre metadata; missing genres and failed optional enrichment do not fail
transfers. The worker validates audio and reads embedded tags using ffprobe,
with queue metadata as a fallback for title, artist and album.

New posts and collections are private and shared read-only with the configured
group. Reused posts must belong to the worker account or user PK 1 and be
accessible to the worker. Existing posts are not modified merely because they
are reused; ensure such posts are also accessible to the intended aiode users.

## Build and run

From the crate directory:

```sh
cp .env.secret.example .env.secret
chmod 600 .env.secret
# Edit .env.secret before starting the worker.
cargo build --release
./target/release/transfer-worker
```

On Windows, run `target\release\transfer-worker.exe` from the crate directory.
For systemd, set `WorkingDirectory` to the crate directory, `ExecStart` to the
release executable, `User` to an account with staging permissions, and
`Restart=on-failure`. Logs are written to stdout and date-based files in `logs/`.

## Processing and recovery

- Tasks are claimed in short PostgreSQL transactions using `FOR UPDATE SKIP
  LOCKED`. Group scheduling interleaves independent submissions while preserving
  the order of items within each group, including retry backoff.
- The worker revalidates redirect mappings against filebroker before downloading.
  Spotify downloads use the OnTheSpot queue; YouTube downloads use yt-dlp with
  the AAC preset, M4A output, embedded metadata and thumbnail. Filebroker's
  object deduplication and matching source URLs allow reuse after interruptions.
- yt-dlp filters out active and upcoming YouTube livestreams and streams still
  being processed before downloading media. These transfers go directly to
  `FAILED` without a retry. Finished recordings (`was_live`) are eligible.
- The post result and new redirect mapping are persisted before cleanup. Retries
  reuse a valid persisted result and retain its original completion classification.
  Failed cleanup is logged; retained files and receipts may require manual cleanup.
- Source-keyed groups synchronize once every transfer has reached a terminal
  status. Permanently failed items are omitted; successful posts retain source
  order. Groups with no successful items leave existing collections unchanged.
  Subsequent submissions of the same source reuse its global collection, regardless
  of guild. Collection music tags are recomputed from resolved posts (up to 100
  tags); unrelated tags and group grants are preserved. Legacy groups without a
  source key use incremental collection updates.
- Collection synchronization is independent of media retries. Source-keyed groups
  with successful posts and no collection association remain eligible after a
  restart until their independent failure count reaches `TRANSFER_MAX_ATTEMPTS`.
  Synchronization uses the same exponential retry backoff settings as media transfers
  without consuming media retries. A newer synchronized submission takes precedence
  over an older deferred one. Exhausted groups retain their successful media results;
  a new submission can synchronize the source again, or an administrator can reset
  `collection_fail_count` and `next_collection_attempt_at` on the unsynchronized group.
- OnTheSpot's `Unavailable` status and known YouTube errors for private, removed,
  blocked, region-restricted or otherwise unavailable videos immediately mark
  the transfer `FAILED`. The worker counts the failed attempt once and schedules
  no retry, so later items in the group can proceed.
- Ordinary failures, including timeouts and unknown download errors, use
  exponential retry backoff. Database session failures
  trigger reconnects after ten seconds without consuming a media retry. Failed
  authentication before claiming work also does not consume retries.
- Spotify API rate limits defer the affected transfer without incrementing its
  failure count. Before enqueueing or retrying a download, and while waiting for
  one, the worker checks OnTheSpot's `/system/rate-limit` diagnostics. It uses the
  original `retry_after` plus `last_event` rather than OnTheSpot's capped cooldown.
  An explicit rate-limit error without a usable diagnostic deadline falls back to
  five minutes. Deferral persists `next_attempt_at` and releases the claim locks;
  later items in the same group wait, while unrelated transfers and collection
  synchronization can proceed. Existing filebroker mappings and completed staging
  downloads can still be reused. OnTheSpot's diagnostic state is in memory, so a
  provider restart may require rediscovering a rate limit for other transfers.
  The worker does not cancel downloads or control OnTheSpot's internal retries.

### Concurrent workers

Each worker uses its own database session. The claim transaction acquires
session-level advisory locks for the transfer PK, media source and collection
source (when present). These are nonblocking; unrelated work can proceed even
when an identity is locked. Completion or retry status is persisted before the
locks are released. All locks are automatically released when the owning session
ends, including when a claim transaction fails and the worker reconnects.
Collection finalization acquires the same collection-source lock, without a
media or task lock, and persists its result or retry timestamp before release.

Between tasks, workers recover abandoned `IN_PROGRESS` rows using a row lock
and a transaction-level advisory lock probe. Live claims are not recovered,
regardless of their `locked_at` age. Recovery does not increment the retry count.
TCP keepalives help detect broken connections but are not a fixed recovery
deadline. A hung worker that retains its PostgreSQL session must be terminated.
Use the same lock protocol, filebroker backend, account and sharing group for
all workers. Stop incompatible workers before upgrading the lock protocol.

Workers can share a dedicated OnTheSpot instance or use separate installations.
Use a separate local work directory for each worker, retained across that
worker's restarts. This avoids overlapping local subprocess output and cleanup
if a database session is lost. Recovery by a different worker may need to
acquire the media again and cannot clean up files in the original work directory. Monitor work and staging
storage and remove orphaned files only when no transfer or provider download is
using them.

### Remote-operation limitations

PostgreSQL locks serialize cooperating workers; they do not fence operations
already accepted by an external API. A connection loss or ambiguous HTTP failure
can leave a remote download or upload running after local ownership is lost.
The worker checks queue entries, persisted mappings and existing uploads on
retry, but remote operations are not exactly-once. For example, an interrupted
collection creation before its PK is saved can leave an orphaned collection.
OnTheSpot cleanup checks the matching completed queue entry and local path;
receipts whose original entry cannot be verified are retained rather than
blindly deleting files. Manual changes to provider queues or collections should
not be made concurrently with worker operations.

## Tests

```sh
cargo fmt --check
cargo check
cargo test
```

The ignored integration test uses independent PostgreSQL sessions to verify
concurrent claims, identity exclusion, recovery and retry ordering. Run it only
against a disposable database; it creates and drops a private schema:

```sh
TRANSFER_TEST_DATABASE_URL=postgresql://localhost/aiode_transfer_test cargo test concurrent_claims_and_recovery -- --ignored
```

The tests do not exercise live providers. Before deployment, smoke-test one
permitted transfer from each provider and verify playback, access, collection
synchronization and cleanup.
