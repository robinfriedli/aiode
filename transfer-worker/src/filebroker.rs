use crate::{
    config::Config,
    media::{Metadata, split_tags},
};
use anyhow::{Context, Result, ensure};
use reqwest::{
    Client, RequestBuilder, Response, StatusCode, Url,
    multipart::{Form, Part},
};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::{
    path::Path,
    time::{Duration, Instant},
};
use tokio::fs;
use tokio_util::io::ReaderStream;

#[derive(Debug, Deserialize)]
struct User {
    pk: i64,
    user_name: String,
}

#[derive(Deserialize)]
struct LoginResponse {
    token: String,
    expiration_secs: u64,
    user: User,
}

struct Login {
    token: String,
    expiry: Instant,
    user_pk: i64,
}

#[derive(Debug, Deserialize)]
pub struct Post {
    pub pk: i64,
    pub title: Option<String>,
    source_url: Option<String>,
    create_user: User,
    tags: Vec<TagUsage>,
}

impl Tag {
    fn is_music_tag(&self) -> bool {
        self.tag_name.eq_ignore_ascii_case("music")
            || matches!(self.tag_category.as_deref(), Some("artist" | "genre"))
    }
}

impl Post {
    pub fn music_tag_pks(&self) -> Vec<i64> {
        self.tags
            .iter()
            .filter(|usage| usage.tag.is_music_tag())
            .map(|usage| usage.tag.pk)
            .collect()
    }
}

#[derive(Deserialize)]
struct S3Object {
    object_key: String,
}

#[derive(Deserialize)]
struct UploadResponse {
    s3_object: S3Object,
    posts: Vec<Post>,
}

#[derive(Deserialize)]
struct CreatedEntity {
    pk: i64,
}

#[derive(Deserialize)]
struct CreateTagsResponse {
    existing_tags: Vec<CreatedEntity>,
    inserted_tags: Vec<CreatedEntity>,
}

#[derive(Serialize)]
struct GroupAccess {
    group_pk: i64,
    write: bool,
}

#[derive(Debug, Deserialize)]
struct Tag {
    pk: i64,
    tag_name: String,
    tag_category: Option<String>,
}

#[derive(Debug, Deserialize)]
struct TagUsage {
    tag: Tag,
}

#[derive(Debug, Deserialize)]
struct Collection {
    create_user: User,
    is_editable: bool,
    tags: Vec<TagUsage>,
}

pub struct Filebroker<'a> {
    config: &'a Config,
    http: Client,
    login: Option<Login>,
}

impl<'a> Filebroker<'a> {
    pub fn new(config: &'a Config) -> Result<Self> {
        let http = Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .timeout(config.http_timeout)
            .redirect(reqwest::redirect::Policy::none())
            .build()?;
        Ok(Self {
            config,
            http,
            login: None,
        })
    }

    pub async fn ensure_login(&mut self) -> Result<()> {
        if self
            .login
            .as_ref()
            .is_some_and(|login| login.expiry > Instant::now() + Duration::from_secs(10))
        {
            return Ok(());
        }
        self.login = None;
        let response = self
            .http
            .post(self.url("login")?)
            .json(&json!({
                "user_name": self.config.filebroker_username,
                "password": self.config.filebroker_password,
            }))
            .send()
            .await
            .context("Filebroker login request failed")?;
        let login: LoginResponse = response_json(response)
            .await
            .context("Filebroker login failed")?;
        ensure!(
            login.expiration_secs > 0,
            "Invalid filebroker token lifetime"
        );
        self.login = Some(Login {
            token: login.token,
            user_pk: login.user.pk,
            expiry: Instant::now()
                + Duration::from_secs(login.expiration_secs.saturating_mul(2) / 3),
        });
        log::info!(
            "Authenticated to filebroker as user {}",
            login.user.user_name
        );
        Ok(())
    }

    fn url(&self, route: &str) -> Result<Url> {
        Ok(self.config.filebroker_api_url.join(route)?)
    }

    fn preferred(&self, post: &Post) -> bool {
        post.create_user.pk == 1
            || self
                .login
                .as_ref()
                .is_some_and(|login| login.user_pk == post.create_user.pk)
    }

    async fn send(&mut self, request: RequestBuilder) -> Result<Response> {
        self.ensure_login().await?;
        let token = &self
            .login
            .as_ref()
            .context("Missing filebroker login")?
            .token;
        let response = request.bearer_auth(token).send().await?;
        if response.status() == StatusCode::UNAUTHORIZED {
            // The next attempt will authenticate again. Do not automatically replay
            // mutating requests or streaming multipart bodies.
            self.login = None;
        }
        Ok(response)
    }

    async fn json<T: DeserializeOwned>(&mut self, request: RequestBuilder) -> Result<T> {
        response_json(self.send(request).await?).await
    }

    fn group_access(&self) -> [GroupAccess; 1] {
        [GroupAccess {
            group_pk: self.config.filebroker_group_pk,
            write: false,
        }]
    }

    pub async fn preferred_mapped_post(&mut self, pk: i64) -> Result<Option<Post>> {
        let request = self
            .http
            .get(self.url(&format!("get-post/{pk}"))?)
            .query(&[("exclude_window", true)]);
        let response = self.send(request).await?;
        let status = response.status();
        if status == StatusCode::NOT_FOUND {
            return Ok(None);
        }
        if status == StatusCode::FORBIDDEN {
            let body: Value = response
                .json()
                .await
                .context("Invalid filebroker error response")?;
            if body["error_code"].as_i64() == Some(403_001) {
                // Missing and inaccessible posts use the same error code.
                return Ok(None);
            }
            anyhow::bail!("Filebroker returned {status}: {body}");
        }
        let post: Post = response_json(response).await?;
        Ok(self.preferred(&post).then_some(post))
    }

    pub async fn upload(
        &mut self,
        path: &Path,
        source_url: &str,
        metadata: &Metadata,
        spotify: bool,
    ) -> Result<(Post, bool)> {
        let file = fs::File::open(path).await?;
        let length = file.metadata().await?.len();
        ensure!(length > 0, "Downloaded file is empty");
        let name = path
            .file_name()
            .and_then(|name| name.to_str())
            .context("Invalid upload filename")?
            .to_owned();
        let part =
            Part::stream_with_length(reqwest::Body::wrap_stream(ReaderStream::new(file)), length)
                .file_name(name)
                .mime_str("application/octet-stream")?;
        let request = self
            .http
            .post(self.url(&format!("upload/{}", self.config.filebroker_broker_pk))?)
            .header("Filebroker-Upload-Size", length.to_string())
            .multipart(Form::new().part("file", part));
        let upload: UploadResponse = self
            .json(request)
            .await
            .context("Uploading media to filebroker")?;

        // The upload endpoint deduplicates objects by hash. In particular, this can
        // recover a post created immediately before a crash. Never reuse an arbitrary
        // user's post, or a different source URL merely because the file is identical.
        if let Some(existing) = upload
            .posts
            .into_iter()
            .find(|post| self.preferred(post) && post.source_url.as_deref() == Some(source_url))
        {
            return Ok((existing, true));
        }

        let tags = if spotify {
            self.spotify_tags(metadata).await?
        } else {
            Vec::new()
        };
        let title = metadata
            .title
            .as_ref()
            .map(|title| title.chars().take(300).collect::<String>());
        let request = self.http.post(self.url("create-post")?).json(&json!({
            "s3_object": upload.s3_object.object_key,
            "source_url": source_url,
            "title": title,
            "selected_tags": tags,
            "is_public": false,
            "public_edit": false,
            "group_access": self.group_access(),
        }));
        let created: Post = self
            .json(request)
            .await
            .context("Creating filebroker post")?;
        Ok((created, false))
    }

    async fn music_tag_pk(&mut self) -> Result<i64> {
        let request = self
            .http
            .post(self.url("create-tags")?)
            .json(&json!({"tag_names": ["music"]}));

        let tags: CreateTagsResponse = self.json(request).await?;

        Ok(tags
            .existing_tags
            .into_iter()
            .chain(tags.inserted_tags)
            .next()
            .context("Filebroker did not return the music tag")?
            .pk)
    }

    async fn spotify_tags(&mut self, metadata: &Metadata) -> Result<Vec<i64>> {
        let music_pk = self.music_tag_pk().await?;
        let mut pks = Vec::new();

        for (enabled, category, value, parent_pk) in [
            (
                self.config.create_artist_tags,
                "artist",
                metadata.artist.as_deref(),
                None,
            ),
            (
                self.config.create_genre_tags,
                "genre",
                metadata.genre.as_deref(),
                Some(music_pk),
            ),
        ] {
            if !enabled {
                continue;
            }

            let names = split_tags(value, &self.config.metadata_separator);
            if names.is_empty() {
                continue;
            }

            match self.get_or_create_tags(category, names, parent_pk).await {
                Ok(tags) => pks.extend(tags),
                Err(e) => log::error!("Failed to enrich {category} tags: {e:#}"),
            }
        }

        let mut seen = HashSet::from([music_pk]);
        Ok(std::iter::once(music_pk)
            .chain(pks.into_iter().filter(|pk| seen.insert(*pk)).take(99))
            .collect())
    }

    async fn get_or_create_tags(
        &mut self,
        category: &str,
        names: Vec<String>,
        parent_pk: Option<i64>,
    ) -> Result<Vec<i64>> {
        // create-tags performs the case-insensitive get-or-create atomically and
        // tells us which tags are NEW. Do not use upsert-tag on existing names:
        // that could overwrite the category of another user's tag.
        let request = self
            .http
            .post(self.url("create-tags")?)
            .json(&json!({"tag_names": names}));
        let tags: CreateTagsResponse = self.json(request).await?;
        let mut pks: Vec<i64> = tags.existing_tags.into_iter().map(|tag| tag.pk).collect();
        for tag in tags.inserted_tags {
            let request = self
                .http
                .post(self.url(&format!("update-tag/{}", tag.pk))?)
                .json(&json!({
                    "tag_category": category,
                    "added_parent_pks": parent_pk.map(|pk| vec![pk]),
                }));
            // A tag-category failure should not make the media transfer fail.
            // Existing tags are never recategorized, even on a subsequent retry.
            if let Err(e) = self.json::<Value>(request).await {
                log::error!(
                    "Failed to categorize new tag #{} as {category}: {e:#}",
                    tag.pk
                );
            }
            pks.push(tag.pk);
        }
        Ok(pks)
    }

    pub async fn create_collection(
        &mut self,
        title: &str,
        post_pks: &[i64],
        tag_pks: &[i64],
    ) -> Result<i64> {
        let request = self.http.post(self.url("create-collection")?).json(&json!({
            "title": title,
            "post_pks": post_pks,
            "selected_tags": tag_pks,
            "is_public": false,
            "public_edit": false,
            "group_access": self.group_access(),
        }));

        let collection: CreatedEntity = self
            .json(request)
            .await
            .context("Creating filebroker collection")?;

        Ok(collection.pk)
    }

    /// Synchronize the complete source snapshot; keep manually assigned non-music
    /// tags and other group grants. Recompute artist/genre tags instead of keeping
    /// those of removed tracks. Filebroker's 100-tag limit applies to the total.
    pub async fn sync_collection(
        &mut self,
        collection_pk: Option<i64>,
        title: &str,
        post_pks: &[i64],
        contains_spotify: bool,
    ) -> Result<i64> {
        ensure!(
            !post_pks.is_empty() && post_pks.len() <= 10000,
            "Invalid collection size"
        );
        let existing = if let Some(pk) = collection_pk {
            let request = self.http.get(self.url(&format!("get-collection/{pk}"))?);
            let response = self.send(request).await?;
            if response.status() == StatusCode::NOT_FOUND {
                None
            } else if response.status() == StatusCode::FORBIDDEN {
                let body: Value = response.json().await?;
                // The server reports deleted and inaccessible collections alike.
                // Do not overwrite an object we cannot inspect.
                ensure!(
                    body["error_code"].as_i64() == Some(403_001),
                    "Cannot access collection {pk}"
                );
                None
            } else {
                let collection: Collection = response_json(response).await?;
                ensure!(
                    self.login
                        .as_ref()
                        .is_some_and(|login| login.user_pk == collection.create_user.pk)
                        && collection.is_editable,
                    "Refusing to overwrite collection {pk} not owned by the worker"
                );
                Some((pk, collection))
            }
        } else {
            None
        };

        // Deduplicate tag fetches, but preserve the original post order and any
        // repeated post PKs representing distinct source IDs.
        let mut candidates: HashMap<i64, (u8, usize)> = HashMap::new();
        let mut seen = HashSet::new();
        let distinct: Vec<i64> = post_pks
            .iter()
            .copied()
            .filter(|pk| seen.insert(*pk))
            .collect();
        for batch in distinct.chunks(100) {
            let pks = batch
                .iter()
                .map(i64::to_string)
                .collect::<Vec<_>>()
                .join(",");
            let request = self.http.get(self.url(&format!("get-posts/{pks}"))?);
            let posts: Vec<Post> = self
                .json(request)
                .await
                .context("Loading collection posts")?;
            ensure!(
                posts.len() == batch.len() && posts.iter().all(|post| self.preferred(post)),
                "Collection contains missing or non-preferred posts"
            );
            for post in posts {
                for usage in post
                    .tags
                    .into_iter()
                    .filter(|usage| usage.tag.is_music_tag())
                {
                    let priority = if usage.tag.tag_name.eq_ignore_ascii_case("music") {
                        0
                    } else if usage.tag.tag_category.as_deref() == Some("genre") {
                        1
                    } else {
                        2
                    };
                    let entry = candidates.entry(usage.tag.pk).or_insert((priority, 0));
                    entry.1 += 1;
                }
            }
        }
        // Older reused Spotify posts may not have a music tag. Include it on
        // the collection anyway; filebroker removes redundant ancestor tags.
        if contains_spotify && !candidates.values().any(|(priority, _)| *priority == 0) {
            candidates.insert(self.music_tag_pk().await?, (0, 0));
        }
        let mut ranked: Vec<_> = candidates.into_iter().collect();
        ranked.sort_unstable_by_key(|(pk, (priority, count))| {
            (*priority, std::cmp::Reverse(*count), *pk)
        });
        let mut tag_pks: Vec<i64> = existing
            .as_ref()
            .map(|(_, collection)| {
                collection
                    .tags
                    .iter()
                    .filter(|usage| !usage.tag.is_music_tag())
                    .map(|usage| usage.tag.pk)
                    .collect()
            })
            .unwrap_or_default();
        let mut seen_tags: HashSet<i64> = tag_pks.iter().copied().collect();
        let remaining = 100_usize.saturating_sub(tag_pks.len());
        if ranked
            .iter()
            .filter(|(pk, _)| !seen_tags.contains(pk))
            .count()
            > remaining
        {
            log::warn!(
                "Collection music tags exceed filebroker's 100-tag limit; retaining highest-priority tags"
            );
        }
        tag_pks.extend(
            ranked
                .into_iter()
                .map(|(pk, _)| pk)
                .filter(|pk| seen_tags.insert(*pk))
                .take(remaining),
        );

        if let Some((pk, _)) = existing {
            let request = self
                .http
                .post(self.url(&format!("edit-collection/{pk}"))?)
                .json(&json!({
                    "title": title,
                    "post_pks_overwrite": post_pks,
                    "tag_pks_overwrite": tag_pks,
                    "added_group_access": self.group_access(),
                    "duplicate_mode": "ignore",
                }));
            let _: Value = self
                .json(request)
                .await
                .context("Synchronizing filebroker collection")?;
            Ok(pk)
        } else {
            self.create_collection(title, post_pks, &tag_pks).await
        }
    }

    pub async fn append_collection(
        &mut self,
        collection_pk: i64,
        post_pk: i64,
        tag_pks: &[i64],
    ) -> Result<()> {
        let request = self
            .http
            .get(self.url(&format!("get-collection/{collection_pk}"))?);

        let collection: Collection = self.json(request).await?;

        let existing: HashSet<i64> = collection.tags.iter().map(|usage| usage.tag.pk).collect();

        let remaining = 100_usize.saturating_sub(existing.len());

        let added_tags: Vec<i64> = tag_pks
            .iter()
            .copied()
            .filter(|pk| !existing.contains(pk))
            .take(remaining)
            .collect();

        let request = self
            .http
            .post(self.url(&format!("edit-collection/{collection_pk}"))?)
            .json(&json!({
                "added_post_pks": [post_pk],
                "added_tag_pks": added_tags,
                "duplicate_mode": "skip",
            }));

        let _: Value = self
            .json(request)
            .await
            .context("Adding post to filebroker collection")?;

        Ok(())
    }
}

async fn response_json<T: DeserializeOwned>(response: Response) -> Result<T> {
    let status = response.status();
    // Log only status/error code, not response bodies that could contain secrets.
    if !status.is_success() {
        let body: Value = response.json().await.unwrap_or(Value::Null);
        anyhow::bail!(
            "Filebroker request failed ({status}, error code {})",
            body["error_code"]
        );
    }
    response
        .json()
        .await
        .context("Decoding filebroker API response")
}
