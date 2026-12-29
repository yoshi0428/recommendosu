package com.recommendosu.bot;

import com.recommendosu.shared.dto.Recommendation;
import com.recommendosu.shared.dto.RecommendationPageResponse;
import com.recommendosu.shared.dto.RecommendationResponse;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.MessageEmbed;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Thread-safe pagination state for one {@code /rec} or {@code /similar} Discord message:
 * prefetches aligned 50-row chunks and runs page transitions atomically under one lock.
 */
final class PaginationSession {
    record ParsedButtonAction(String recommendationId, Action action) {}

    record RenderedPage(MessageEmbed embed, ActionRow buttons) {}

    enum Action {
        BACK_10("back10", "« 10", -10, true),
        PREV("prev", "Previous", -1, true),
        NEXT("next", "Next", 1, false),
        FWD_10("fwd10", "10 »", 10, false);

        final String idSuffix;
        final String label;
        final int pageDelta;
        final boolean backward;

        Action(String idSuffix, String label, int pageDelta, boolean backward) {
            this.idSuffix = idSuffix;
            this.label = label;
            this.pageDelta = pageDelta;
            this.backward = backward;
        }

        String customId(String recId) {
            return "rec:" + recId + ":" + idSuffix;
        }

        static Optional<ParsedButtonAction> parseCustomId(String id) {
            if (id == null || !id.startsWith("rec:")) {
                return Optional.empty();
            }
            String[] parts = id.split(":");
            if (parts.length != 3) {
                return Optional.empty();
            }
            for (Action action : values()) {
                if (action.idSuffix.equals(parts[2])) {
                    return Optional.of(new ParsedButtonAction(parts[1], action));
                }
            }
            return Optional.empty();
        }
    }

    final long ownerId;
    private final long playerId;
    private final String username;
    private final String recommendationId;
    private final int totalCount;
    private final int pageCount;
    private int page = 0;
    private int chunkOffset = 0;
    private List<Recommendation> chunkRows;
    private volatile long lastTouchedMs = System.currentTimeMillis();

    PaginationSession(long ownerId, long playerId, String username, RecommendationResponse result) {
        this.ownerId = ownerId;
        this.playerId = playerId;
        this.username = username;
        this.recommendationId = result.recommendationId();
        this.totalCount = result.totalCount();
        this.pageCount = Math.max(1, (int) Math.ceil((double) totalCount / RecommendOsuBot.RECOMMENDATIONS_PER_PAGE));
        this.chunkRows = result.recommendations() == null ? List.of() : result.recommendations();
    }

    boolean isExpired() {
        return (System.currentTimeMillis() - lastTouchedMs) > RecommendOsuBot.VIEW_TIMEOUT_MS;
    }

    synchronized RenderedPage initialPage(BackendClient backend) {
        return renderPageAt(backend, 0);
    }

    synchronized RenderedPage turnPage(BackendClient backend, Action action) {
        return renderPageAt(backend, Math.clamp((long) page + action.pageDelta, 0, pageCount - 1));
    }

    private RenderedPage renderPageAt(BackendClient backend, int targetPage) {
        int start = targetPage * RecommendOsuBot.RECOMMENDATIONS_PER_PAGE;
        int end = Math.min(start + RecommendOsuBot.RECOMMENDATIONS_PER_PAGE, totalCount);
        // Fetch aligned 50-row chunks (10 pages) so stepping page-by-page hits the backend at most once every 10 clicks.
        if (!(chunkOffset <= start && end <= chunkOffset + chunkRows.size())) {
            int newChunkOffset = start - (start % RecommendOsuBot.RECOMMENDATION_CHUNK_SIZE);
            RecommendationPageResponse chunk = backend.recommendationPage(
                    recommendationId, ownerId, newChunkOffset, RecommendOsuBot.RECOMMENDATION_CHUNK_SIZE);
            chunkOffset = newChunkOffset;
            chunkRows = chunk.recommendations() == null ? List.of() : chunk.recommendations();
        }
        int from = Math.max(0, start - chunkOffset);
        int to = Math.min(chunkRows.size(), end - chunkOffset);
        List<Recommendation> rows = from >= to ? List.of() : chunkRows.subList(from, to);
        page = targetPage;
        lastTouchedMs = System.currentTimeMillis();

        List<String> lines = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            lines.add(BotFormatter.formatRecommendation(start + i + 1, rows.get(i)));
        }
        MessageEmbed embed = new EmbedBuilder()
                .setAuthor("Recommendations for " + username,
                        RecommendOsuBot.OSU_USER_URL + playerId,
                        RecommendOsuBot.OSU_AVATAR_URL + playerId)
                .setDescription(String.join("\n\n", lines))
                .setColor(RecommendOsuBot.EMBED_COLOR)
                .setFooter(String.format(Locale.US, "Page %,d/%,d · %,d matching maps · full list at %s",
                        page + 1, pageCount, totalCount, RecommendOsuBot.SITE_HOST))
                .build();

        boolean atStart = page == 0;
        boolean atEnd = page >= pageCount - 1;
        List<Button> buttons = new ArrayList<>(Action.values().length);
        for (Action action : Action.values()) {
            buttons.add(Button.secondary(action.customId(recommendationId), action.label)
                    .withDisabled(action.backward ? atStart : atEnd));
        }
        return new RenderedPage(embed, ActionRow.of(buttons));
    }
}
