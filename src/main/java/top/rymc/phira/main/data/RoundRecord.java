package top.rymc.phira.main.data;

import java.util.List;

/**
 * One finished round: what was played, by whom, and how everyone scored.
 *
 * <p>Written once when the round ends, never updated afterwards.
 */
public record RoundRecord(
        String id,
        String roomId,
        int chartId,
        String chartName,
        long startedAt,
        long finishedAt,
        List<PlayerResult> results,
        boolean aborted
) {

    public RoundRecord(String id, String roomId, int chartId, String chartName,
                       long startedAt, long finishedAt, List<PlayerResult> results) {
        this(id, roomId, chartId, chartName, startedAt, finishedAt, results, false);
    }

    public RoundRecord {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Round record id must not be blank");
        }
        results = List.copyOf(results);
    }

    /** A single player's outcome, including the points this round awarded. */
    public record PlayerResult(
            int playerId,
            String playerName,
            int rank,
            int score,
            double accuracy,
            double std,
            int gainedPoints,
            int totalPoints
    ) {
    }

    /** Flattened view used when listing one player's history. */
    public record PlayerRound(
            String recordId,
            String roomId,
            int chartId,
            String chartName,
            long finishedAt,
            PlayerResult result
    ) {
    }
}
