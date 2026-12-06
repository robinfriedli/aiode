package net.robinfriedli.aiode.entities;

import jakarta.persistence.*;
import org.hibernate.annotations.Check;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

@Entity
@Table(name = "filebroker_transfer", indexes = {
    @Index(name = "filebroker_transfer_guild_pk_idx", columnList = "guild_id, pk"),
    @Index(name = "filebroker_transfer_status_creation_idx", columnList = "status, creation_timestamp"),
    @Index(name = "filebroker_transfer_group_idx", columnList = "fk_transfer_group, pk")
})
@Check(name = "filebroker_transfer_source_check", constraints = "num_nonnulls(spotify_id, youtube_id) = 1")
public class FilebrokerTransfer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "pk")
    private long pk;

    @Column(name = "creation_timestamp", nullable = false)
    @ColumnDefault("now()")
    private Instant creationTimestamp = Instant.now();

    @Column(name = "guild_id", nullable = false)
    private String guildId;

    @Column(name = "spotify_id")
    private String spotifyId;

    @Column(name = "youtube_id")
    private String youTubeId;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "fk_transfer_group", foreignKey = @ForeignKey(name = "filebroker_transfer_group_fkey"))
    private FilebrokerTransferGroup transferGroup;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    @ColumnDefault("'PENDING'")
    private FilebrokerTransferStatus status = FilebrokerTransferStatus.PENDING;

    @Column(name = "source_title", length = 300)
    private String sourceTitle;

    @Column(name = "filebroker_pk")
    private Long fileBrokerPk;

    // Preserve the initial result across retries of collection synchronization.
    @Column(name = "result_already_exists")
    private Boolean resultAlreadyExists;

    @Column(name = "locked_at")
    private Instant lockedAt;

    @Column(name = "fail_count", nullable = false)
    @ColumnDefault("0")
    private int failCount;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    public FilebrokerTransfer() {
    }

    public FilebrokerTransfer(String guildId, String spotifyId, String youTubeId, String sourceTitle, FilebrokerTransferGroup transferGroup) {
        if ((spotifyId == null) == (youTubeId == null)) {
            throw new IllegalArgumentException("Exactly one source ID is required");
        }
        this.guildId = guildId;
        this.spotifyId = spotifyId;
        this.youTubeId = youTubeId;
        this.transferGroup = transferGroup;
        this.sourceTitle = sourceTitle;
    }

    public void completeWithExistingPost(long postPk) {
        this.fileBrokerPk = postPk;
        this.resultAlreadyExists = true;
        this.status = FilebrokerTransferStatus.ALREADY_EXISTS;
    }

    public long getPk() {
        return pk;
    }

    public Instant getCreationTimestamp() {
        return creationTimestamp;
    }

    public String getGuildId() {
        return guildId;
    }

    public String getSpotifyId() {
        return spotifyId;
    }

    public String getYouTubeId() {
        return youTubeId;
    }

    public FilebrokerTransferGroup getTransferGroup() {
        return transferGroup;
    }

    public FilebrokerTransferStatus getStatus() {
        return status;
    }

    public String getSourceTitle() {
        return sourceTitle;
    }

    public Long getFileBrokerPk() {
        return fileBrokerPk;
    }

    public Instant getLockedAt() {
        return lockedAt;
    }

    public int getFailCount() {
        return failCount;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }
}
