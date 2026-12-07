package net.robinfriedli.aiode.entities;

import jakarta.persistence.*;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

@Entity
@Table(name = "filebroker_transfer_group", indexes = {
    @Index(name = "filebroker_transfer_group_source_idx", columnList = "source_key, pk")
})
public class FilebrokerTransferGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "pk")
    private long pk;

    @Column(name = "creation_timestamp", nullable = false)
    @ColumnDefault("now()")
    private Instant creationTimestamp = Instant.now();

    // Provider/type-qualified playlist or album ID; not scoped to the submitting guild.
    @Column(name = "source_key")
    private String sourceKey;

    @Column(name = "collection_title")
    private String collectionTitle;

    @Column(name = "collection_pk")
    private Long collectionPk;

    @Column(name = "last_claimed_at")
    private Instant lastClaimedAt;

    @Column(name = "collection_fail_count", nullable = false)
    @ColumnDefault("0")
    private int collectionFailCount;

    @Column(name = "next_collection_attempt_at")
    private Instant nextCollectionAttemptAt;

    public FilebrokerTransferGroup() {
    }

    public FilebrokerTransferGroup(String sourceKey, String collectionTitle) {
        this.sourceKey = sourceKey;
        this.collectionTitle = collectionTitle;
    }

    public long getPk() {
        return pk;
    }

    public Instant getCreationTimestamp() {
        return creationTimestamp;
    }

    public String getSourceKey() {
        return sourceKey;
    }

    public String getCollectionTitle() {
        return collectionTitle;
    }

    public Long getCollectionPk() {
        return collectionPk;
    }

    public Instant getLastClaimedAt() {
        return lastClaimedAt;
    }

    public int getCollectionFailCount() {
        return collectionFailCount;
    }

    public Instant getNextCollectionAttemptAt() {
        return nextCollectionAttemptAt;
    }
}
