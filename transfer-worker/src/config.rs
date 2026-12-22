use anyhow::{Context, Result, ensure};
use reqwest::Url;
use std::{
    env,
    path::{Path, PathBuf},
    str::FromStr,
    time::Duration,
};

pub struct Config {
    pub database_url: String,
    pub pg_enable_ssl: bool,
    pub pg_ssl_cert_path: Option<PathBuf>,
    pub onthespot_url: Url,
    pub onthespot_container_root: PathBuf,
    pub onthespot_host_root: PathBuf,
    pub filebroker_api_url: Url,
    pub filebroker_username: String,
    pub filebroker_password: String,
    pub filebroker_broker_pk: i64,
    pub filebroker_group_pk: i64,
    pub work_dir: PathBuf,
    pub yt_dlp: PathBuf,
    pub yt_dlp_cookies: Option<PathBuf>,
    pub ffprobe: PathBuf,
    pub poll_interval: Duration,
    pub download_timeout: Duration,
    pub http_timeout: Duration,
    pub max_attempts: i32,
    pub retry_base_seconds: i64,
    pub retry_max_seconds: i64,
    pub create_artist_tags: bool,
    pub create_genre_tags: bool,
    pub metadata_separator: String,
}

impl Config {
    pub fn load() -> Result<Self> {
        for file in [".env.local", ".env.secret", ".env"] {
            if Path::new(file).try_exists()? {
                // Parsing errors must not silently fall back to another file. Do
                // not print the invalid line; it could contain credentials.
                dotenvy::from_path(file).map_err(|_| anyhow::anyhow!("Failed to load {file}"))?;
            }
        }

        let config = Self {
            database_url: required("TRANSFER_DATABASE_URL")?,
            pg_enable_ssl: value("TRANSFER_PG_ENABLE_SSL", false)?,
            pg_ssl_cert_path: env::var_os("TRANSFER_PG_SSL_CERT_PATH").map(PathBuf::from),
            onthespot_url: base_url("TRANSFER_ONTHESPOT_URL", "http://127.0.0.1:6767")?,
            onthespot_container_root: path(
                "TRANSFER_ONTHESPOT_CONTAINER_ROOT",
                "/root/Music/OnTheSpot/aiode-transfer",
            ),
            onthespot_host_root: path(
                "TRANSFER_ONTHESPOT_HOST_ROOT",
                "/data/onthespot/Music/aiode-transfer",
            ),
            filebroker_api_url: base_url(
                "TRANSFER_FILEBROKER_API_URL",
                "https://filebroker.io/api/",
            )?,
            filebroker_username: required("TRANSFER_FILEBROKER_USERNAME")?,
            filebroker_password: required("TRANSFER_FILEBROKER_PASSWORD")?,
            filebroker_broker_pk: required_value("TRANSFER_FILEBROKER_BROKER_PK")?,
            filebroker_group_pk: required_value("TRANSFER_FILEBROKER_GROUP_PK")?,
            work_dir: path("TRANSFER_WORK_DIR", "./work"),
            yt_dlp: path("TRANSFER_YT_DLP", "yt-dlp"),
            yt_dlp_cookies: env::var_os("TRANSFER_YT_DLP_COOKIES")
                .filter(|path| !path.is_empty())
                .map(PathBuf::from),
            ffprobe: path("TRANSFER_FFPROBE", "ffprobe"),
            poll_interval: Duration::from_secs(value("TRANSFER_POLL_SECONDS", 5)?),
            download_timeout: Duration::from_secs(value("TRANSFER_DOWNLOAD_TIMEOUT_SECONDS", 900)?),
            http_timeout: Duration::from_secs(value("TRANSFER_HTTP_TIMEOUT_SECONDS", 300)?),
            max_attempts: value("TRANSFER_MAX_ATTEMPTS", 5)?,
            retry_base_seconds: value("TRANSFER_RETRY_BASE_SECONDS", 60)?,
            retry_max_seconds: value("TRANSFER_RETRY_MAX_SECONDS", 3600)?,
            create_artist_tags: value("TRANSFER_CREATE_ARTIST_TAGS", true)?,
            create_genre_tags: value("TRANSFER_CREATE_GENRE_TAGS", true)?,
            metadata_separator: env::var("TRANSFER_METADATA_SEPARATOR")
                .unwrap_or_else(|_| "; ".into()),
        };
        ensure!(
            config.filebroker_broker_pk > 0 && config.filebroker_group_pk > 0,
            "Broker and group PKs must be positive"
        );
        ensure!(
            config.max_attempts > 0,
            "TRANSFER_MAX_ATTEMPTS must be positive"
        );
        ensure!(
            config.retry_base_seconds > 0 && config.retry_max_seconds >= config.retry_base_seconds,
            "Invalid retry intervals"
        );
        ensure!(
            !config.poll_interval.is_zero()
                && !config.download_timeout.is_zero()
                && !config.http_timeout.is_zero(),
            "Timeouts and polling interval must be positive"
        );
        ensure!(
            !config.metadata_separator.trim().is_empty(),
            "Metadata separator must not be blank"
        );
        ensure!(
            config.onthespot_container_root.has_root(),
            "OnTheSpot container root must be rooted"
        );
        ensure!(
            config.onthespot_host_root.is_absolute(),
            "OnTheSpot host root must be absolute: {:?}",
            config.onthespot_host_root
        );
        Ok(config)
    }
}

fn required(key: &str) -> Result<String> {
    let value = env::var(key).with_context(|| format!("Missing {key}"))?;
    ensure!(!value.trim().is_empty(), "{key} must not be blank");
    Ok(value)
}

fn required_value<T: FromStr>(key: &str) -> Result<T> {
    required(key)?
        .parse()
        .map_err(|_| anyhow::anyhow!("Invalid {key}"))
}

fn value<T: FromStr>(key: &str, default: T) -> Result<T> {
    match env::var(key) {
        Ok(s) => s.parse().map_err(|_| anyhow::anyhow!("Invalid {key}")),
        Err(env::VarError::NotPresent) => Ok(default),
        Err(e) => Err(e.into()),
    }
}

fn path(key: &str, default: &str) -> PathBuf {
    env::var_os(key)
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(default))
}

fn base_url(key: &str, default: &str) -> Result<Url> {
    let value = env::var(key).unwrap_or_else(|_| default.into());
    let url = Url::parse(&format!("{}/", value.trim_end_matches('/')))
        .with_context(|| format!("Invalid {key}"))?;
    ensure!(
        matches!(url.scheme(), "http" | "https")
            && url.host_str().is_some()
            && url.query().is_none()
            && url.fragment().is_none(),
        "Invalid {key}"
    );
    Ok(url)
}
