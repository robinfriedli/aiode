package net.robinfriedli.aiode.audio.spotify;

import java.sql.*;
import java.time.LocalDate;

/**
 * Short PostgreSQL operations shared by playback's read and asynchronous write paths.
 */
final class SpotifyRedirectIndexStore {

    record Mapping(Long filebrokerPk, String youtubeId, String soundCloudUri) {
        static final Mapping EMPTY = new Mapping(null, null, null);

        Mapping withFilebrokerPk(Long pk) {
            return new Mapping(pk, youtubeId, soundCloudUri);
        }

        boolean isEmpty() {
            return filebrokerPk == null && youtubeId == null && soundCloudUri == null;
        }
    }

    // xmin changes on every UPDATE, including the Rust worker's upsert of an identical value.
    // Never carry a managed Hibernate entity across a remote lookup or into the write executor.
    record Snapshot(long pk, String revision, Mapping mapping, LocalDate lastUpdated) {
    }

    private SpotifyRedirectIndexStore() {
    }

    static Snapshot read(Connection connection, String spotifyId) throws SQLException {
        try (
            PreparedStatement statement = connection.prepareStatement("""
                SELECT pk, xmin::text, filebroker_pk, youtube_id, soundcloud_uri, last_updated
                FROM spotify_redirect_index WHERE spotify_id = ?
                """)
        ) {
            statement.setString(1, spotifyId);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                return new Snapshot(
                    rows.getLong(1),
                    rows.getString(2),
                    new Mapping(
                        rows.getObject(3, Long.class),
                        rows.getString(4),
                        rows.getString(5)
                    ),
                    rows.getObject(6, LocalDate.class)
                );
            }
        }
    }

    /**
     * A stale resolver must never overwrite a concurrent worker/playback write. The caller
     * supplies the snapshot captured BEFORE any external lookup. False is an expected conflict.
     * A null refreshedOn means this resolution did not complete a successful refresh.
     */
    static boolean persist(
        Connection connection,
        String spotifyId,
        String kind,
        Snapshot previous,
        Mapping mapping,
        LocalDate refreshedOn,
        LocalDate usedOn
    ) throws SQLException {
        if (previous == null) {
            if (mapping.isEmpty()) {
                return true; // Do not negatively cache a new, unresolved track.
            }
            try (
                PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO spotify_redirect_index
                        (spotify_id, filebroker_pk, youtube_id, soundcloud_uri, last_updated, last_used, fk_spotify_item_kind)
                    SELECT ?, ?, ?, ?, ?, ?, pk FROM spotify_item_kind WHERE unique_id = ?
                    ON CONFLICT (spotify_id) DO NOTHING
                    """)
            ) {
                statement.setString(1, spotifyId);
                bindMapping(statement, 2, mapping);
                setDate(statement, 5, refreshedOn);
                setDate(statement, 6, usedOn);
                statement.setString(7, kind);
                return statement.executeUpdate() == 1;
            }
        }

        if (previous.mapping().equals(mapping) && refreshedOn == null) {
            if (usedOn != null) {
                touch(connection, spotifyId, usedOn);
            }
            return true;
        }

        // PostgreSQL rechecks the predicate after waiting for a concurrent UPDATE.
        // No row lock is held during filebroker, YouTube or SoundCloud requests.
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE spotify_redirect_index
            SET filebroker_pk = ?, youtube_id = ?, soundcloud_uri = ?, last_updated = ?,
                last_used = GREATEST(last_used, ?)
            WHERE pk = ? AND spotify_id = ? AND xmin::text = ?
            """)) {
            bindMapping(statement, 1, mapping);
            setDate(statement, 4, refreshedOn != null ? refreshedOn : previous.lastUpdated());
            setDate(statement, 5, usedOn);
            statement.setLong(6, previous.pk());
            statement.setString(7, spotifyId);
            statement.setString(8, previous.revision());
            return statement.executeUpdate() == 1;
        }
    }

    private static void touch(Connection connection, String spotifyId, LocalDate usedOn) throws SQLException {
        // Never regress last_used, and don't write a new tuple for repeated plays on the same day.
        try (PreparedStatement statement = connection.prepareStatement("""
            UPDATE spotify_redirect_index SET last_used = ?
            WHERE spotify_id = ? AND (last_used IS NULL OR last_used < ?)
            """)) {
            setDate(statement, 1, usedOn);
            statement.setString(2, spotifyId);
            setDate(statement, 3, usedOn);
            statement.executeUpdate();
        }
    }

    private static void bindMapping(PreparedStatement statement, int offset, Mapping mapping) throws SQLException {
        statement.setObject(offset, mapping.filebrokerPk(), Types.BIGINT);
        statement.setString(offset + 1, mapping.youtubeId());
        statement.setString(offset + 2, mapping.soundCloudUri());
    }

    private static void setDate(PreparedStatement statement, int index, LocalDate date) throws SQLException {
        statement.setDate(index, date != null ? Date.valueOf(date) : null);
    }
}
