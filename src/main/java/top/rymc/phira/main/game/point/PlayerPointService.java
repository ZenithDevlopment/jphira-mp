package top.rymc.phira.main.game.point;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import top.rymc.phira.main.data.RoundRecord;
import top.rymc.phira.main.game.player.Player;
import top.rymc.phira.main.game.record.RoundRecordService;
import top.rymc.phira.main.util.ExecutorServiceManager;
import top.rymc.phira.main.util.GsonUtil;
import top.rymc.phira.main.util.ThreadFactoryCompat;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Player points and the durable round-settlement ledger.
 *
 * <p>All mutations are serialized by {@link #lock}. A settlement first writes the new points and
 * its round id (plus the archive record, when supplied) to one atomically replaced JSON document,
 * and only then publishes the new in-memory state. Consequently a restart can never award the
 * same round twice, even if the process died before the round was appended to the history.
 *
 * <p>The legacy {@code Map<Integer, PointData>} document is still accepted. New documents have
 * {@code players} and {@code settled_rounds} fields; points and idempotency keys therefore share
 * the same atomic commit.
 */
public final class PlayerPointService {

    private static final Path DEFAULT_POINT_FILE = Path.of("data", "player-points.json");
    private static final Type LEGACY_POINT_TYPE = new TypeToken<Map<Integer, PointData>>() {
    }.getType();
    private static final long SAVE_INTERVAL_SECONDS = 5;
    private static final Logger LOGGER = LogManager.getLogger(PlayerPointService.class);

    /** Loaded lazily so isolated tests do not start the production saver. */
    private static final class DefaultHolder {
        private static final PlayerPointService INSTANCE =
                new PlayerPointService(DEFAULT_POINT_FILE, true);
    }

    private final Path pointFile;
    private final Object lock = new Object();
    private final Map<Integer, PointData> points = new LinkedHashMap<>();
    private final Map<String, SettlementEntry> settlements = new LinkedHashMap<>();
    private final Set<Integer> settledRecordIds = new HashSet<>();

    private boolean dirty;
    private long version;
    private long updatedAt;
    private List<RankEntry> rankingCache;
    private long rankingCacheVersion = -1;

    /** Isolated instance used by tests. */
    PlayerPointService(Path pointFile) {
        this(pointFile, false);
    }

    private PlayerPointService(Path pointFile, boolean autoSave) {
        this.pointFile = Objects.requireNonNull(pointFile, "pointFile").toAbsolutePath();
        load();
        if (autoSave) {
            startAutoSave();
        }
    }

    private static PlayerPointService instance() {
        return DefaultHolder.INSTANCE;
    }

    /** Read-only personal summary. Looking up a player never creates a points row. */
    public static PointSummary getSummary(Player player) {
        return instance().summary(player.getId());
    }

    /** Read-only personal summary by id, useful for API and recovery code. */
    public static PointSummary getSummary(int playerId) {
        return instance().summary(playerId);
    }

    PointSummary summary(int playerId) {
        synchronized (lock) {
            PointData data = points.get(playerId);
            if (data == null) {
                return new PointSummary(0, 0, 0, 0, 0);
            }
            return new PointSummary(data.points, getRankLocked(playerId), data.validRounds,
                    data.wins, data.lastPlayedAt);
        }
    }

    PointSummary summary(Player player) {
        return summary(player.getId());
    }

    /** Legacy single-player mutation. New round settlement should use {@link #settleRound}. */
    public static int addPoints(Player player, int points) {
        return instance().addPointsInternal(player, points);
    }

    int addPointsInternal(Player player, int points) {
        synchronized (lock) {
            PointData current = this.points.get(player.getId());
            int total = addClamped(current == null ? 0 : current.points, points);
            if (current == null && total == 0) {
                return 0;
            }
            PointData updated = new PointData(player.getName(), total,
                    current == null ? 0 : current.validRounds,
                    current == null ? 0 : current.wins,
                    current == null ? 0 : current.lastPlayedAt);
            this.points.put(player.getId(), updated);
            markDirtyLocked();
            return total;
        }
    }

    /**
     * Legacy non-idempotent batch mutation, retained for source compatibility.
     * Use {@link #settleRound(String, Map, Map, Map)} for finished rounds.
     */
    public static Map<Integer, Integer> addPointsBatch(Map<Integer, Integer> gainedByPlayerId,
                                                       Map<Integer, String> nameByPlayerId) {
        return instance().addPointsBatchInternal(gainedByPlayerId, nameByPlayerId);
    }

    Map<Integer, Integer> addPointsBatchInternal(Map<Integer, Integer> gainedByPlayerId,
                                                 Map<Integer, String> nameByPlayerId) {
        Objects.requireNonNull(gainedByPlayerId, "gainedByPlayerId");
        Objects.requireNonNull(nameByPlayerId, "nameByPlayerId");
        Map<Integer, Integer> gainedSnapshot = new LinkedHashMap<>(gainedByPlayerId);
        Map<Integer, String> nameSnapshot = new LinkedHashMap<>(nameByPlayerId);
        synchronized (lock) {
            Map<Integer, PointData> updated = new LinkedHashMap<>(this.points);
            Map<Integer, Integer> totals = new LinkedHashMap<>();
            boolean changed = false;
            for (Map.Entry<Integer, Integer> award : gainedSnapshot.entrySet()) {
                int playerId = award.getKey();
                PointData current = updated.get(playerId);
                int total = addClamped(current == null ? 0 : current.points, award.getValue());
                totals.put(playerId, total);
                if (current == null && total == 0) {
                    continue;
                }
                String name = nameSnapshot.get(playerId);
                updated.put(playerId, new PointData(name != null ? name : currentName(current),
                        total, current == null ? 0 : current.validRounds,
                        current == null ? 0 : current.wins,
                        current == null ? 0 : current.lastPlayedAt));
                changed = true;
            }
            if (changed) {
                this.points.clear();
                this.points.putAll(updated);
                markDirtyLocked();
            }
            return java.util.Collections.unmodifiableMap(totals);
        }
    }

    /** Read-only totals for players, without creating rows for absent ids. */
    public static Map<Integer, Integer> getTotals(Collection<Integer> playerIds) {
        return instance().totalsInternal(playerIds);
    }

    Map<Integer, Integer> totalsInternal(Collection<Integer> playerIds) {
        Objects.requireNonNull(playerIds, "playerIds");
        synchronized (lock) {
            Map<Integer, Integer> totals = new LinkedHashMap<>();
            for (int playerId : playerIds) {
                PointData data = points.get(playerId);
                totals.put(playerId, data == null ? 0 : data.points);
            }
            return java.util.Collections.unmodifiableMap(totals);
        }
    }

    /**
     * Atomically settles a round without archive metadata. The compact ledger still preserves
     * totals for idempotency, but only the overload accepting {@link RoundRecord} can reconstruct
     * a missing history entry after a crash.
     */
    public static SettlementResult settleRound(String roundId,
                                               Map<Integer, Integer> gainedByPlayerId,
                                               Map<Integer, String> nameByPlayerId,
                                               Map<Integer, RoundStats> statsByPlayerId) {
        return instance().settleInternal(roundId, gainedByPlayerId, nameByPlayerId,
                statsByPlayerId, null);
    }

    /**
     * Atomically settles a round and journals the complete archive record. {@code gainedPoints}
     * and player names are read from the record; {@code totalPoints} is replaced with the newly
     * committed totals. The record id must equal {@code roundId}.
     */
    public static SettlementResult settleRound(String roundId, RoundRecord roundRecord,
                                               Map<Integer, RoundStats> statsByPlayerId) {
        Objects.requireNonNull(roundRecord, "roundRecord");
        validateRoundId(roundId);
        if (!roundId.equals(roundRecord.id())) {
            throw new IllegalArgumentException("roundRecord.id must equal roundId");
        }
        Map<Integer, Integer> gained = new LinkedHashMap<>();
        Map<Integer, String> names = new LinkedHashMap<>();
        for (RoundRecord.PlayerResult result : roundRecord.results()) {
            if (gained.put(result.playerId(), result.gainedPoints()) != null) {
                throw new IllegalArgumentException("Duplicate player in round record: " + result.playerId());
            }
            names.put(result.playerId(), result.playerName());
        }
        return instance().settleInternal(roundId, gained, names, statsByPlayerId, roundRecord);
    }

    SettlementResult settleInternal(String roundId, Map<Integer, Integer> gainedByPlayerId,
                                    Map<Integer, String> nameByPlayerId,
                                    Map<Integer, RoundStats> statsByPlayerId,
                                    RoundRecord roundRecord) {
        validateRoundId(roundId);
        Objects.requireNonNull(gainedByPlayerId, "gainedByPlayerId");
        Objects.requireNonNull(nameByPlayerId, "nameByPlayerId");
        Objects.requireNonNull(statsByPlayerId, "statsByPlayerId");
        Map<Integer, Integer> gained = new LinkedHashMap<>(gainedByPlayerId);
        Map<Integer, String> names = new LinkedHashMap<>(nameByPlayerId);
        Map<Integer, RoundStats> stats = new LinkedHashMap<>(statsByPlayerId);
        synchronized (lock) {
            SettlementEntry existing = settlements.get(roundId);
            if (existing != null) {
                // Allows a caller to retry a compact settlement with full archive metadata.
                if (!existing.archived && existing.roundRecord == null && roundRecord != null) {
                    SettlementEntry upgraded = existing.withRecord(
                            completeRecord(roundRecord, existing.awardedPlayers));
                    persistOrThrowLocked(this.points, withSettlement(settlements, roundId, upgraded));
                    settlements.put(roundId, upgraded);
                    dirty = false;
                    return result(upgraded, true);
                }
                return result(existing, true);
            }

            Map<Integer, PointData> updated = new LinkedHashMap<>(this.points);
            List<AwardedPlayer> awarded = new ArrayList<>(gained.size());
            Set<Integer> seenRecordIds = new HashSet<>();
            Set<Integer> updatedRecordIds = new HashSet<>(settledRecordIds);
            for (Map.Entry<Integer, Integer> award : gained.entrySet()) {
                int playerId = award.getKey();
                PointData current = updated.get(playerId);
                RoundStats roundStats = stats.get(playerId);
                int phiraRecordId = roundStats == null ? 0 : roundStats.phiraRecordId();
                boolean duplicateRecord = phiraRecordId > 0
                        && (!seenRecordIds.add(phiraRecordId) || !updatedRecordIds.add(phiraRecordId));
                int gainedPoints = duplicateRecord ? 0 : award.getValue();
                int total = addClamped(current == null ? 0 : current.points, gainedPoints);
                boolean valid = roundStats != null && roundStats.validRound() && !duplicateRecord;
                boolean won = valid && roundStats.won();
                long lastPlayedAt = valid
                        ? Math.max(current == null ? 0 : current.lastPlayedAt, roundStats.lastPlayedAt())
                        : current == null ? 0 : current.lastPlayedAt;
                String suppliedName = names.get(playerId);
                String name = suppliedName != null ? suppliedName : currentName(current);
                if (current != null || total != 0 || valid) {
                    updated.put(playerId, new PointData(name, total,
                            valid ? incrementClamped(current == null ? 0 : current.validRounds)
                                    : current == null ? 0 : current.validRounds,
                            won ? incrementClamped(current == null ? 0 : current.wins)
                                    : current == null ? 0 : current.wins,
                            lastPlayedAt));
                }
                awarded.add(new AwardedPlayer(playerId, name, gainedPoints, total, phiraRecordId));
            }

            RoundRecord completedRecord = roundRecord == null
                    ? null : completeRecord(roundRecord, awarded);
            SettlementEntry entry = new SettlementEntry(roundId, System.currentTimeMillis(),
                    false, List.copyOf(awarded), completedRecord);
            Map<String, SettlementEntry> updatedSettlements = withSettlement(settlements, roundId, entry);

            // Commit points + idempotency key + recovery record before changing memory or returning.
            persistOrThrowLocked(updated, updatedSettlements);
            this.points.clear();
            this.points.putAll(updated);
            settlements.put(roundId, entry);
            settledRecordIds.clear();
            settledRecordIds.addAll(updatedRecordIds);
            invalidateRankingLocked();
            updatedAt = System.currentTimeMillis();
            return result(entry, false);
        }
    }

    public static boolean isSettled(String roundId) {
        return instance().isSettledInternal(roundId);
    }

    public static boolean isRecordSettled(int phiraRecordId) {
        return phiraRecordId > 0 && instance().isRecordSettledInternal(phiraRecordId);
    }

    boolean isRecordSettledInternal(int phiraRecordId) {
        synchronized (lock) {
            return settledRecordIds.contains(phiraRecordId);
        }
    }

    boolean isSettledInternal(String roundId) {
        synchronized (lock) {
            return settlements.containsKey(roundId);
        }
    }

    /**
     * Makes a journaled round durable in {@link RoundRecordService} before marking it archived in
     * the points document. Returns false for compact settlements or already archived rounds.
     */
    public static boolean archiveRound(String roundId) {
        return instance().archiveRoundInternal(roundId);
    }

    boolean archiveRoundInternal(String roundId) {
        synchronized (lock) {
            SettlementEntry entry = settlements.get(roundId);
            if (entry == null || entry.archived || entry.roundRecord == null) {
                return false;
            }
            RoundRecord recoverable = entry.roundRecord;
            Optional<RoundRecord> existingRecord = RoundRecordService.find(recoverable.id());
            if (existingRecord.isPresent() && !existingRecord.get().equals(recoverable)) {
                throw new IllegalStateException("Conflicting round record id: " + recoverable.id());
            }
            RoundRecordService.appendIfAbsent(recoverable);
            if (!RoundRecordService.flushSafely()) {
                throw new IllegalStateException("Round record was not persisted; settlement remains recoverable");
            }
            SettlementEntry archived = entry.archived();
            persistOrThrowLocked(this.points, withSettlement(settlements, roundId, archived));
            settlements.put(roundId, archived);
            dirty = false;
            return true;
        }
    }

    /** Complete records which were committed to points but not yet durably archived. */
    public static List<RoundRecord> getPendingRoundRecords() {
        return instance().pendingRoundRecordsInternal();
    }

    List<RoundRecord> pendingRoundRecordsInternal() {
        synchronized (lock) {
            List<RoundRecord> pending = new ArrayList<>();
            for (SettlementEntry entry : settlements.values()) {
                if (!entry.archived && entry.roundRecord != null) {
                    pending.add(entry.roundRecord);
                }
            }
            return List.copyOf(pending);
        }
    }

    /**
     * Recovery entry point for the main startup path, after {@link RoundRecordService#preload()}.
     * Already present record ids are harmless because archival uses append-if-absent.
     */
    public static int recoverPendingRounds() {
        return instance().recoverPendingRoundsInternal();
    }

    int recoverPendingRoundsInternal() {
        List<RoundRecord> pending = pendingRoundRecordsInternal();
        int recovered = 0;
        for (RoundRecord record : pending) {
            if (archiveRoundInternal(record.id())) {
                recovered++;
            }
        }
        return recovered;
    }

    public static List<String> getTopRankingLines(int limit) {
        return instance().topRankingLinesInternal(limit);
    }

    List<String> topRankingLinesInternal(int limit) {
        synchronized (lock) {
            return getRankingLocked().stream()
                    .limit(Math.max(0, limit))
                    .map(entry -> String.format("#%d %s：%d 分", entry.rank(), entry.name(), entry.points()))
                    .toList();
        }
    }

    /** Compatible top-N list. Competition ranks may contain gaps and ties. */
    public static List<RankEntry> getRankingSnapshot(int limit) {
        return instance().rankingSnapshotInternal(limit);
    }

    List<RankEntry> rankingSnapshotInternal(int limit) {
        return rankingPageInternal(limit, 0).entries();
    }

    /** Returns one immutable page and the total number of ranked players. */
    public static RankingPage getRankingSnapshot(int limit, int offset) {
        return instance().rankingPageInternal(limit, offset);
    }

    public static RankingPage getRankingPage(int limit, int offset) {
        return getRankingSnapshot(limit, offset);
    }

    RankingPage rankingPageInternal(int limit, int offset) {
        synchronized (lock) {
            List<RankEntry> ranking = getRankingLocked();
            int safeOffset = Math.max(0, offset);
            int safeLimit = Math.max(0, limit);
            if (safeOffset >= ranking.size() || safeLimit == 0) {
                return new RankingPage(List.of(), ranking.size());
            }
            int end = safeOffset + Math.min(safeLimit, ranking.size() - safeOffset);
            List<RankEntry> entries = List.copyOf(ranking.subList(safeOffset, end));
            return new RankingPage(entries, ranking.size());
        }
    }

    /** Zero means that the player is not currently eligible for the formal ranking. */
    public static int getRank(int playerId) {
        return instance().rankInternal(playerId);
    }

    public static Optional<RankEntry> getRankEntry(int playerId) {
        return instance().rankEntryInternal(playerId);
    }

    Optional<RankEntry> rankEntryInternal(int playerId) {
        synchronized (lock) {
            return getRankingLocked().stream()
                    .filter(entry -> entry.playerId() == playerId)
                    .findFirst();
        }
    }

    public static long getUpdatedAt() {
        return instance().updatedAt();
    }

    long updatedAt() {
        synchronized (lock) {
            return updatedAt;
        }
    }

    int rankInternal(int playerId) {
        synchronized (lock) {
            return getRankLocked(playerId);
        }
    }

    /** Re-reads the file after an import, discarding anything not yet flushed. */
    public static synchronized void reload() {
        instance().reloadInternal();
    }

    void reloadInternal() {
        synchronized (lock) {
            points.clear();
            settlements.clear();
            settledRecordIds.clear();
            dirty = false;
            load();
        }
    }

    public record TransferResult(int imported, String backupFile) {
    }

    /**
     * Imports points and their settlement ledger under the settlement lock. The backup callback is
     * invoked after flushing and before replacement; DataTransferService must use this API instead
     * of writing player-points.json and reloading it outside the lock.
     */
    public static TransferResult importJson(String document, boolean merge,
                                            Callable<String> backup) throws IOException {
        return instance().importJsonInternal(document, merge, backup);
    }

    TransferResult importJsonInternal(String document, boolean merge,
                                      Callable<String> backup) throws IOException {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(backup, "backup");
        if (document.isBlank()) {
            throw new IllegalArgumentException("内容为空");
        }
        synchronized (lock) {
            PointDocument incoming = parsePointDocument(document);
            if (!flushInternal()) {
                throw new IOException("Failed to flush player points before import");
            }
            String backupFile;
            try {
                backupFile = backup.call();
            } catch (Exception e) {
                throw new IOException("Failed to back up player points before import", e);
            }
            Map<Integer, PointData> updatedPoints = merge
                    ? new LinkedHashMap<>(points) : new LinkedHashMap<>();
            updatedPoints.putAll(incoming.players);
            Map<String, SettlementEntry> updatedSettlements = merge
                    ? new LinkedHashMap<>(settlements) : new LinkedHashMap<>();
            updatedSettlements.putAll(incoming.settledRounds);
            Set<Integer> updatedRecordIds = collectRecordIds(updatedSettlements);

            // The file is the commit point. A failed write leaves both file and memory untouched.
            persistLocked(updatedPoints, updatedSettlements);
            points.clear();
            points.putAll(updatedPoints);
            settlements.clear();
            settlements.putAll(updatedSettlements);
            settledRecordIds.clear();
            settledRecordIds.addAll(updatedRecordIds);
            dirty = false;
            updatedAt = pointFile.toFile().lastModified();
            invalidateRankingLocked();
            return new TransferResult(updatedPoints.size(), backupFile == null ? "" : backupFile);
        }
    }

    private static Set<Integer> collectRecordIds(Map<String, SettlementEntry> settlementState) {
        Set<Integer> recordIds = new HashSet<>();
        for (SettlementEntry entry : settlementState.values()) {
            for (AwardedPlayer player : entry.awardedPlayers) {
                if (player.recordId > 0) {
                    recordIds.add(player.recordId);
                }
            }
        }
        return recordIds;
    }

    private static PointDocument parsePointDocument(String document) {
        JsonElement root = parseDocument(document);
        JsonObject object = requireObject(root, "玩家积分必须是对象");
        Gson gson = GsonUtil.getGson();
        boolean enveloped = object.has("version") || object.has("players")
                || object.has("settled_rounds");
        if (!enveloped) {
            validatePlayers(object, "Legacy players");
            Map<Integer, PointData> players = gson.fromJson(object, LEGACY_POINT_TYPE);
            return new PointDocument(2, players == null ? Map.of() : players, Map.of());
        }

        requireOnlyFields(object, "version", "players", "settled_rounds");
        int version = requireInt(requireField(object, "version"), "Points version");
        if (version != 2) {
            throw new IllegalArgumentException("Unsupported player points version: " + version);
        }
        JsonObject players = requireObject(requireField(object, "players"), "Points players");
        JsonObject settlements = requireObject(requireField(object, "settled_rounds"),
                "Points settled_rounds");
        validatePlayers(players, "Points players");
        validateSettlements(settlements);
        PointDocument parsed = gson.fromJson(object, PointDocument.class);
        Map<String, SettlementEntry> normalized = new LinkedHashMap<>();
        parsed.settledRounds.forEach((key, entry) -> normalized.put(key, entry.normalized(key)));
        return new PointDocument(2, new LinkedHashMap<>(parsed.players), normalized);
    }

    private static void validatePlayers(JsonObject players, String label) {
        Set<Integer> ids = new HashSet<>();
        for (Map.Entry<String, JsonElement> entry : players.entrySet()) {
            int playerId = parsePlayerId(entry.getKey());
            if (!ids.add(playerId)) {
                throw new IllegalArgumentException(label + " 包含重复玩家 ID: " + playerId);
            }
            JsonObject data = requireObject(entry.getValue(), "Point data must be an object: " + playerId);
            requireOnlyFields(data, "name", "points", "valid_rounds", "wins", "last_played_at");
            if (data.has("name")) {
                requireString(data.get("name"), "Point data name");
            }
            validateNonNegativeInt(data, "points", playerId);
            validateNonNegativeInt(data, "valid_rounds", playerId);
            validateNonNegativeInt(data, "wins", playerId);
            if (data.has("last_played_at")
                    && requireLong(data.get("last_played_at"), "Point data last_played_at") < 0) {
                throw new IllegalArgumentException("Point data last_played_at must not be negative");
            }
        }
    }

    private static void validateSettlements(JsonObject settlements) {
        Set<Integer> recordIds = new HashSet<>();
        for (Map.Entry<String, JsonElement> entry : settlements.entrySet()) {
            String key = entry.getKey();
            if (key.isBlank()) {
                throw new IllegalArgumentException("Settlement id must not be blank");
            }
            JsonObject settlement = requireObject(entry.getValue(), "Settlement must be an object: " + key);
            requireOnlyFields(settlement, "round_id", "settled_at", "archived",
                    "awarded_players", "round_record");
            String roundId = requireString(requireField(settlement, "round_id"), "Settlement round_id");
            if (!key.equals(roundId)) {
                throw new IllegalArgumentException("Settlement key does not match round_id: " + key);
            }
            if (requireLong(requireField(settlement, "settled_at"), "Settlement settled_at") < 0) {
                throw new IllegalArgumentException("Settlement settled_at must not be negative");
            }
            requireBoolean(requireField(settlement, "archived"), "Settlement archived");
            JsonArray awarded = requireArray(requireField(settlement, "awarded_players"),
                    "Settlement awarded_players");
            Map<Integer, AwardedPlayer> awards = new LinkedHashMap<>();
            for (JsonElement element : awarded) {
                JsonObject award = requireObject(element, "Awarded player must be an object");
                requireOnlyFields(award, "player_id", "name", "gained_points", "total_points", "record_id");
                int playerId = requireInt(requireField(award, "player_id"), "Awarded player_id");
                int gainedPoints = requireInt(requireField(award, "gained_points"), "Awarded gained_points");
                int totalPoints = requireInt(requireField(award, "total_points"), "Awarded total_points");
                int recordId = award.has("record_id")
                        ? requireInt(award.get("record_id"), "Awarded record_id") : 0;
                String name = award.has("name")
                        ? requireString(award.get("name"), "Awarded player name") : null;
                if (playerId <= 0 || gainedPoints < 0 || totalPoints < 0 || recordId < 0) {
                    throw new IllegalArgumentException("Awarded player contains an illegal value");
                }
                if (awards.put(playerId, new AwardedPlayer(playerId, name, gainedPoints,
                        totalPoints, recordId)) != null) {
                    throw new IllegalArgumentException("Duplicate awarded player id: " + playerId);
                }
                if (recordId > 0 && !recordIds.add(recordId)) {
                    throw new IllegalArgumentException("Duplicate settled Phira record id: " + recordId);
                }
            }
            if (settlement.has("round_record")) {
                RoundRecord record = RoundRecordService.parseRecord(settlement.get("round_record"));
                if (!roundId.equals(record.id()) || record.results().size() != awards.size()) {
                    throw new IllegalArgumentException("Settlement round_record does not match its awards");
                }
                for (RoundRecord.PlayerResult result : record.results()) {
                    AwardedPlayer award = awards.get(result.playerId());
                    if (award == null || result.gainedPoints() != award.gainedPoints
                            || result.totalPoints() != award.totalPoints) {
                        throw new IllegalArgumentException(
                                "Round record result does not match its settlement award");
                    }
                }
            }
        }
    }

    private static void validateNonNegativeInt(JsonObject object, String field, int playerId) {
        if (object.has(field) && requireInt(object.get(field), "Point data " + field) < 0) {
            throw new IllegalArgumentException("Point data " + field + " must not be negative for " + playerId);
        }
    }

    private static int parsePlayerId(String key) {
        try {
            int id = Integer.parseInt(key);
            if (id <= 0) {
                throw new IllegalArgumentException("Player id must be positive: " + key);
            }
            return id;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid player id: " + key, e);
        }
    }

    private static JsonElement parseDocument(String document) {
        try (JsonReader reader = new JsonReader(new StringReader(document))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement parsed = GsonUtil.getGson().getAdapter(JsonElement.class).read(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("JSON 包含多余内容");
            }
            return parsed;
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("不是有效的 JSON", e);
        }
    }

    private static JsonObject requireObject(JsonElement element, String message) {
        if (element == null || !element.isJsonObject()) {
            throw new IllegalArgumentException(message);
        }
        return element.getAsJsonObject();
    }

    private static JsonArray requireArray(JsonElement element, String message) {
        if (element == null || !element.isJsonArray()) {
            throw new IllegalArgumentException(message);
        }
        return element.getAsJsonArray();
    }

    private static JsonElement requireField(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null) {
            throw new IllegalArgumentException("缺少字段 " + field);
        }
        return value;
    }

    private static void requireOnlyFields(JsonObject object, String... allowed) {
        Set<String> fields = Set.of(allowed);
        for (String field : object.keySet()) {
            if (!fields.contains(field)) {
                throw new IllegalArgumentException("未知字段 " + field);
            }
        }
    }

    private static String requireString(JsonElement element, String field) {
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException(field + " 必须是字符串");
        }
        return element.getAsString();
    }

    private static boolean requireBoolean(JsonElement element, String field) {
        if (element == null || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isBoolean()) {
            throw new IllegalArgumentException(field + " 必须是布尔值");
        }
        return element.getAsBoolean();
    }

    private static int requireInt(JsonElement element, String field) {
        if (!isNumber(element)) {
            throw new IllegalArgumentException(field + " 必须是整数");
        }
        try {
            return element.getAsBigDecimal().intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException(field + " 必须是整数", e);
        }
    }

    private static long requireLong(JsonElement element, String field) {
        if (!isNumber(element)) {
            throw new IllegalArgumentException(field + " 必须是整数");
        }
        try {
            return element.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException(field + " 必须是整数", e);
        }
    }

    private static boolean isNumber(JsonElement element) {
        return element != null && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isNumber();
    }

    /** Writes pending legacy mutations immediately, e.g. on shutdown. */
    public static void flush() {
        instance().flushInternal();
    }

    boolean flushInternal() {
        synchronized (lock) {
            if (!dirty) {
                return true;
            }
            try {
                persistLocked(points, settlements);
                dirty = false;
                return true;
            } catch (IOException e) {
                dirty = true;
                LOGGER.error("Failed to save player points", e);
                return false;
            }
        }
    }

    private int getRankLocked(int playerId) {
        for (RankEntry entry : getRankingLocked()) {
            if (entry.playerId() == playerId) {
                return entry.rank();
            }
        }
        return 0;
    }

    /** Builds the ranking from immutable player snapshots, never from live mutable fields. */
    private List<RankEntry> getRankingLocked() {
        if (rankingCache != null && rankingCacheVersion == version) {
            return rankingCache;
        }
        List<PlayerSnapshot> snapshots = new ArrayList<>(points.size());
        points.forEach((id, data) -> {
            if (data.points > 0 || data.validRounds > 0) {
                snapshots.add(new PlayerSnapshot(id, data.name, data.points, data.validRounds,
                        data.wins, data.lastPlayedAt));
            }
        });
        snapshots.sort(Comparator.<PlayerSnapshot>comparingInt(PlayerSnapshot::points).reversed()
                .thenComparingInt(PlayerSnapshot::playerId));
        List<RankEntry> ranking = new ArrayList<>(snapshots.size());
        int rank = 0;
        int previousPoints = Integer.MIN_VALUE;
        for (int i = 0; i < snapshots.size(); i++) {
            PlayerSnapshot snapshot = snapshots.get(i);
            if (i == 0 || snapshot.points() != previousPoints) {
                rank = i + 1;
            }
            previousPoints = snapshot.points();
            ranking.add(new RankEntry(snapshot.playerId(), displayName(snapshot), snapshot.points(),
                    rank, snapshot.validRounds(), snapshot.wins(), snapshot.lastPlayedAt()));
        }
        rankingCache = List.copyOf(ranking);
        rankingCacheVersion = version;
        return rankingCache;
    }

    private void markDirtyLocked() {
        dirty = true;
        updatedAt = System.currentTimeMillis();
        invalidateRankingLocked();
    }

    private void invalidateRankingLocked() {
        version++;
        rankingCache = null;
    }

    private void startAutoSave() {
        ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(
                ThreadFactoryCompat.THREAD_FACTORY_CREATOR.apply("Player-Points-Saver")
        );
        ExecutorServiceManager.registerService(saver);
        saver.scheduleWithFixedDelay(() -> {
            try {
                flushInternal();
            } catch (Exception e) {
                LOGGER.error("Failed to persist player points", e);
            }
        }, SAVE_INTERVAL_SECONDS, SAVE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void load() {
        if (!Files.exists(pointFile)) {
            version++;
            rankingCache = null;
            return;
        }
        try (Reader reader = Files.newBufferedReader(pointFile, StandardCharsets.UTF_8)) {
            JsonElement root = JsonParser.parseReader(reader);
            if (root == null || root.isJsonNull()) {
                version++;
                rankingCache = null;
                return;
            }
            Gson gson = GsonUtil.getGson();
            Map<Integer, PointData> loadedPoints;
            Map<String, SettlementEntry> loadedSettlements = new LinkedHashMap<>();
            if (root.isJsonObject() && root.getAsJsonObject().has("players")) {
                PointDocument document = gson.fromJson(root, PointDocument.class);
                loadedPoints = document.players == null ? Map.of() : document.players;
                if (document.settledRounds != null) {
                    document.settledRounds.forEach((key, entry) -> {
                        if (entry != null) {
                            loadedSettlements.put(key, entry.normalized(key));
                        }
                    });
                }
            } else {
                loadedPoints = gson.fromJson(root, LEGACY_POINT_TYPE);
                if (loadedPoints == null) {
                    loadedPoints = Map.of();
                }
            }
            points.putAll(loadedPoints);
            settlements.putAll(loadedSettlements);
            settledRecordIds.clear();
            for (SettlementEntry entry : loadedSettlements.values()) {
                for (AwardedPlayer player : entry.awardedPlayers) {
                    if (player.recordId > 0) {
                        settledRecordIds.add(player.recordId);
                    }
                }
            }
            dirty = false;
            updatedAt = pointFile.toFile().lastModified();
            version++;
            rankingCache = null;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load player points", e);
        }
    }

    private void persistOrThrowLocked(Map<Integer, PointData> playerState,
                                      Map<String, SettlementEntry> settlementState) {
        try {
            persistLocked(playerState, settlementState);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to commit player points and settlement ledger", e);
        }
    }

    private void persistLocked(Map<Integer, PointData> playerState,
                               Map<String, SettlementEntry> settlementState) throws IOException {
        PointDocument document = new PointDocument(2, new LinkedHashMap<>(playerState),
                new LinkedHashMap<>(settlementState));
        writeAtomically(pointFile, document);
    }

    private static void writeAtomically(Path target, Object document) throws IOException {
        Path parent = target.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, target.getFileName() + ".", ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary.toFile());
                 Writer writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
                GsonUtil.getGson().toJson(document, writer);
                writer.flush();
                output.getChannel().force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("Atomic file replacement is not supported for " + target, e);
            }
        } finally {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException ignored) {
                // A stale temp file is harmless; never turn a completed commit into a reported failure.
            }
        }
    }

    private Map<String, SettlementEntry> withSettlement(Map<String, SettlementEntry> current,
                                                         String roundId, SettlementEntry entry) {
        Map<String, SettlementEntry> updated = new LinkedHashMap<>(current);
        updated.put(roundId, entry);
        return updated;
    }

    private static RoundRecord completeRecord(RoundRecord source, List<AwardedPlayer> awarded) {
        Map<Integer, AwardedPlayer> byPlayer = new LinkedHashMap<>();
        for (AwardedPlayer player : awarded) {
            byPlayer.put(player.playerId, player);
        }
        List<RoundRecord.PlayerResult> results = new ArrayList<>(source.results().size());
        for (RoundRecord.PlayerResult result : source.results()) {
            AwardedPlayer player = byPlayer.get(result.playerId());
            if (player == null) {
                throw new IllegalArgumentException("No award for round player " + result.playerId());
            }
            results.add(new RoundRecord.PlayerResult(result.playerId(), player.name, result.rank(),
                    result.score(), result.accuracy(), result.std(), player.gainedPoints,
                    player.totalPoints));
        }
        return new RoundRecord(source.id(), source.roomId(), source.chartId(), source.chartName(),
                source.startedAt(), source.finishedAt(), results, source.aborted());
    }

    private static SettlementResult result(SettlementEntry entry, boolean duplicate) {
        Map<Integer, Integer> totals = new LinkedHashMap<>();
        for (AwardedPlayer player : entry.awardedPlayers) {
            totals.put(player.playerId, player.totalPoints);
        }
        return new SettlementResult(totals, duplicate, entry.archived, entry.roundRecord);
    }

    private static void validateRoundId(String roundId) {
        if (roundId == null || roundId.isBlank()) {
            throw new IllegalArgumentException("roundId must not be blank");
        }
    }

    private static int addClamped(int current, int gained) {
        return (int) Math.max(0, Math.min(Integer.MAX_VALUE, (long) current + gained));
    }

    private static int incrementClamped(int value) {
        return value == Integer.MAX_VALUE ? value : value + 1;
    }

    private static String currentName(PointData data) {
        return data == null ? null : data.name;
    }

    private static String displayName(PlayerSnapshot snapshot) {
        return snapshot.name() == null || snapshot.name().isBlank()
                ? "#" + snapshot.playerId() : snapshot.name();
    }

    /** Per-round participation statistics supplied by the room settlement code. */
    public record RoundStats(boolean validRound, boolean won, long lastPlayedAt, int phiraRecordId) {
        public RoundStats(boolean validRound, boolean won, long lastPlayedAt) {
            this(validRound, won, lastPlayedAt, 0);
        }
    }

    public record PointSummary(int points, int rank, int validRounds, int wins, long lastPlayedAt) {
        public PointSummary(int points, int rank) {
            this(points, rank, 0, 0, 0);
        }
    }

    public record RankEntry(int playerId, String name, int points, int rank,
                            int validRounds, int wins, long lastPlayedAt) {
        public RankEntry(int playerId, String name, int points, int rank) {
            this(playerId, name, points, rank, 0, 0, 0);
        }
    }

    public record RankingPage(List<RankEntry> entries, int total) {
        public RankingPage {
            entries = List.copyOf(entries);
        }
    }

    public record SettlementResult(Map<Integer, Integer> totals, boolean duplicate,
                                   boolean archived, RoundRecord roundRecord) {
        public SettlementResult {
            totals = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(totals));
        }

        public boolean needsArchive() {
            return !archived && roundRecord != null;
        }
    }

    /** Immutable input to the ranking comparator. */
    private record PlayerSnapshot(int playerId, String name, int points, int validRounds,
                                  int wins, long lastPlayedAt) {
    }

    /** Published instances are never mutated; updates replace the whole value. */
    public static final class PointData {
        private String name;
        private int points;
        private int validRounds;
        private int wins;
        private long lastPlayedAt;

        private PointData() {
        }

        private PointData(String name, int points, int validRounds, int wins, long lastPlayedAt) {
            this.name = name;
            this.points = points;
            this.validRounds = validRounds;
            this.wins = wins;
            this.lastPlayedAt = lastPlayedAt;
        }

        public String name() {
            return name;
        }

        public int points() {
            return points;
        }

        public int validRounds() {
            return validRounds;
        }

        public int wins() {
            return wins;
        }

        public long lastPlayedAt() {
            return lastPlayedAt;
        }
    }

    private static final class PointDocument {
        private int version;
        private Map<Integer, PointData> players;
        private Map<String, SettlementEntry> settledRounds;

        private PointDocument() {
        }

        private PointDocument(int version, Map<Integer, PointData> players,
                              Map<String, SettlementEntry> settledRounds) {
            this.version = version;
            this.players = players;
            this.settledRounds = settledRounds;
        }
    }

    private static final class SettlementEntry {
        private String roundId;
        private long settledAt;
        private boolean archived;
        private List<AwardedPlayer> awardedPlayers;
        private RoundRecord roundRecord;

        private SettlementEntry() {
        }

        private SettlementEntry(String roundId, long settledAt, boolean archived,
                                List<AwardedPlayer> awardedPlayers, RoundRecord roundRecord) {
            this.roundId = roundId;
            this.settledAt = settledAt;
            this.archived = archived;
            this.awardedPlayers = awardedPlayers;
            this.roundRecord = roundRecord;
        }

        private SettlementEntry normalized(String key) {
            return new SettlementEntry(roundId == null ? key : roundId, settledAt, archived,
                    awardedPlayers == null ? List.of() : List.copyOf(awardedPlayers), roundRecord);
        }

        private SettlementEntry withRecord(RoundRecord record) {
            return new SettlementEntry(roundId, settledAt, archived, awardedPlayers, record);
        }

        private SettlementEntry archived() {
            return new SettlementEntry(roundId, settledAt, true, awardedPlayers, null);
        }
    }

    private static final class AwardedPlayer {
        private int playerId;
        private String name;
        private int gainedPoints;
        private int totalPoints;
        private int recordId;

        private AwardedPlayer() {
        }

        private AwardedPlayer(int playerId, String name, int gainedPoints, int totalPoints, int recordId) {
            this.playerId = playerId;
            this.name = name;
            this.gainedPoints = gainedPoints;
            this.totalPoints = totalPoints;
            this.recordId = recordId;
        }
    }
}
