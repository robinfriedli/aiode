package net.robinfriedli.aiode.entities;

import jakarta.persistence.*;
import org.hibernate.Session;

import java.util.Optional;

@Entity
@Table(name = "youtube_redirect_index")
public class YouTubeRedirectIndex {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "pk")
    private long pk;

    @Column(name = "youtube_id", nullable = false, unique = true)
    private String youTubeId;

    @Column(name = "filebroker_pk", nullable = false)
    private long fileBrokerPk;

    public YouTubeRedirectIndex() {
    }

    public YouTubeRedirectIndex(String youTubeId, long fileBrokerPk) {
        this.youTubeId = youTubeId;
        this.fileBrokerPk = fileBrokerPk;
    }

    public static Optional<YouTubeRedirectIndex> queryExistingIndex(Session session, String youTubeId) {
        return session.createSelectionQuery(
            "from YouTubeRedirectIndex where youTubeId = :id", YouTubeRedirectIndex.class
        ).setParameter("id", youTubeId).uniqueResultOptional();
    }

    public long getPk() {
        return pk;
    }

    public String getYouTubeId() {
        return youTubeId;
    }

    public long getFileBrokerPk() {
        return fileBrokerPk;
    }
}
