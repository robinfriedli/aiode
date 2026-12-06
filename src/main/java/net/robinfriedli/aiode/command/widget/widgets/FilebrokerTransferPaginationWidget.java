package net.robinfriedli.aiode.command.widget.widgets;

import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.robinfriedli.aiode.Aiode;
import net.robinfriedli.aiode.command.widget.AbstractPaginationWidget;
import net.robinfriedli.aiode.command.widget.WidgetRegistry;
import net.robinfriedli.aiode.entities.FilebrokerTransferStatus;
import net.robinfriedli.aiode.persist.StaticSessionProvider;

import java.net.URI;
import java.util.*;

public class FilebrokerTransferPaginationWidget extends AbstractPaginationWidget<FilebrokerTransferPaginationWidget.TransferRow> {

    private static final int PAGE_SIZE = 10;
    private final String guildId;
    private final long maxPk;

    public FilebrokerTransferPaginationWidget(WidgetRegistry registry, Guild guild, MessageChannel channel) {
        super(registry, guild, channel, List.of());
        this.guildId = guild.getId();
        // Stable history boundary for navigation. Statuses remain live, new submissions appear in a new widget.
        this.maxPk = StaticSessionProvider.invokeWithSession(session -> Objects.requireNonNullElse(
            session.createSelectionQuery("select max(t.pk) from FilebrokerTransfer t where t.guildId = :guildId", Long.class)
                .setParameter("guildId", guildId)
                .uniqueResult(),
            0L
        ));
        long count = StaticSessionProvider.invokeWithSession(session ->
            session.createSelectionQuery(
                    "select count(t) from FilebrokerTransfer t where t.guildId = :guildId and t.pk <= :maxPk", Long.class
                )
                .setParameter("guildId", guildId)
                .setParameter("maxPk", maxPk)
                .getSingleResult()
        );
        int pageCount = Math.max(1, Math.toIntExact((count + PAGE_SIZE - 1) / PAGE_SIZE));
        this.pages = new AbstractList<>() {
            @Override
            public List<TransferRow> get(int index) {
                Objects.checkIndex(index, size());
                return loadPage(index);
            }

            @Override
            public int size() {
                return pageCount;
            }
        };
    }

    private List<TransferRow> loadPage(int page) {
        return StaticSessionProvider.invokeWithSession(session ->
            session.createSelectionQuery(
                    """
                            select t.pk, t.spotifyId, t.youTubeId, t.status,
                                   g.pk, g.collectionPk, t.sourceTitle, t.fileBrokerPk
                            from FilebrokerTransfer t left join t.transferGroup g
                            where t.guildId = :guildId and t.pk <= :maxPk order by t.pk desc
                        """,
                    Object[].class
                )
                .setParameter("guildId", guildId)
                .setParameter("maxPk", maxPk)
                .setFirstResult(Math.multiplyExact(page, PAGE_SIZE))
                .setMaxResults(PAGE_SIZE)
                .getResultList()
                .stream()
                .map(row -> new TransferRow(
                    (Long) row[0],
                    (String) row[1],
                    (String) row[2],
                    (FilebrokerTransferStatus) row[3],
                    (Long) row[4],
                    (Long) row[5],
                    (String) row[6],
                    (Long) row[7]
                )).toList()
        );
    }

    @Override
    protected String getTitle() {
        return "Filebroker transfers";
    }

    @Override
    protected String getDescription() {
        return null;
    }

    @Override
    protected EmbedBuilder prepareEmbedBuilder() {
        Map<FilebrokerTransferStatus, Long> counts = StaticSessionProvider.invokeWithSession(session -> {
            Map<FilebrokerTransferStatus, Long> result = new EnumMap<>(FilebrokerTransferStatus.class);
            session.createSelectionQuery(
                    """
                        select t.status, count(t) from FilebrokerTransfer t
                        where t.guildId = :guildId and t.pk <= :maxPk group by t.status
                        """,
                    Object[].class
                )
                .setParameter("guildId", guildId)
                .setParameter("maxPk", maxPk)
                .getResultList()
                .forEach(row -> result.put(
                    (FilebrokerTransferStatus) row[0],
                    (Long) row[1]
                ));
            return result;
        });
        EmbedBuilder embed = new EmbedBuilder();
        for (FilebrokerTransferStatus status : FilebrokerTransferStatus.values()) {
            embed.addField(
                status.getDisplay(),
                String.valueOf(counts.getOrDefault(status, 0L)),
                true
            );
        }
        return embed;
    }

    @Override
    protected void handlePage(EmbedBuilder embed, List<TransferRow> page) {
        if (page.isEmpty()) {
            embed.setDescription("No filebroker transfers submitted by this server.");
            return;
        }
        StringBuilder details = new StringBuilder();
        for (TransferRow transfer : page) {
            boolean spotify = transfer.spotifyId() != null;
            String id = spotify ? transfer.spotifyId() : transfer.youTubeId();
            String sourceUrl = spotify ? "https://open.spotify.com/track/" + id : "https://www.youtube.com/watch?v=" + id;
            String title = displayTitle(transfer.sourceTitle(), id);
            details
                .append('#').append(transfer.pk())
                .append(" — [").append(title).append("](").append(sourceUrl)
                .append(") (").append(spotify ? "Spotify" : "YouTube").append(") — ").append(transfer.status().getDisplay());
            if (transfer.fileBrokerPk() != null) {
                String url = URI
                    .create(Aiode.get().getFilebrokerApi().getBaseUrl())
                    .resolve("/post/" + transfer.fileBrokerPk())
                    .toString();

                details.append(" · [Post #")
                    .append(transfer.fileBrokerPk())
                    .append("](")
                    .append(url)
                    .append(')');
            }
            if (transfer.groupPk() != null) {
                if (transfer.collectionPk() != null) {
                    String url = URI
                        .create(Aiode.get().getFilebrokerApi().getBaseUrl())
                        .resolve("/collection/" + transfer.collectionPk())
                        .toString();
                    details.append(" · [Group #").append(transfer.groupPk()).append("](").append(url).append(')');
                } else {
                    details.append(" · Group #").append(transfer.groupPk());
                }
            }
            details.append('\n');
        }
        embed.setDescription(details.toString());
    }

    private static String displayTitle(String title, String fallback) {
        if (title == null || title.isBlank()) {
            return fallback;
        }
        String normalized = title.replaceAll("\\s+", " ").strip();
        StringBuilder escaped = new StringBuilder();
        for (int offset = 0; offset < normalized.length(); ) {
            int codePoint = normalized.codePointAt(offset);
            boolean escape = "\\[]()`*_~|<>".indexOf(codePoint) >= 0;
            int required = Character.charCount(codePoint) + (escape ? 1 : 0);
            if (escaped.length() + required > 80) {
                escaped.append('…');
                break;
            }
            if (escape) {
                escaped.append('\\');
            }
            escaped.appendCodePoint(codePoint);
            offset += Character.charCount(codePoint);
        }
        return escaped.toString();
    }

    public record TransferRow(
        long pk,
        String spotifyId,
        String youTubeId,
        FilebrokerTransferStatus status,
        Long groupPk,
        Long collectionPk,
        String sourceTitle,
        Long fileBrokerPk
    ) {
    }
}
