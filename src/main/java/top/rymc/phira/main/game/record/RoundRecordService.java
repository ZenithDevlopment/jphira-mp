package top.rymc.phira.main.game.record;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import top.rymc.phira.main.data.RoundRecord;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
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
import java.util.concurrent.atomic.AtomicLong;

/**
 * History of finished rounds.
 *
 * <p>Records are immutable and identified by their stable {@link RoundRecord#id()}. Appends are
 * idempotent by that id, so retrying a settlement recovery cannot duplicate history. The newest
 * records are kept in memory and persisted with atomic file replacement.
 */
public final class RoundRecordService {

    private static final Path DEFAULT_RECORD_FILE = Path.of("data", "round-records.json");
    /** Rounds kept on disk. A busy event night produces a few hundred. */
    private static final int MAX_RECORDS = 1000;
    private static final long SAVE_INTERVAL_SECONDS = 5;
    private static final Type RECORD_LIST_TYPE = new TypeToken<List<RoundRecord>>() {
    }.getType();
    private static final Logger LOGGER = LogManager.getLogger(RoundRecordService.class);

    private static final class DefaultHolder {
        private static final RoundRecordService INSTANCE =
                new RoundRecordService(DEFAULT_RECORD_FILE, true);
    }

    private final Path recordFile;
    /** Newest first, so trimming the tail drops the oldest round. */
    private final Deque<RoundRecord> records = new ArrayDeque<>();
    private final Set<String> recordIds = new HashSet<>();
    private final AtomicLong sequence = new AtomicLong();
    private boolean dirty;

    /** Isolated instance used by tests. */
    RoundRecordService(Path recordFile) {
        this(recordFile, false);
    }

    private RoundRecordService(Path recordFile, boolean autoSave) {
        this.recordFile = Objects.requireNonNull(recordFile, "recordFile").toAbsolutePath();
        if (autoSave) {
            startAutoSave();
        }
    }

    private static RoundRecordService instance() {
        return DefaultHolder.INSTANCE;
    }

    public static void preload() throws IOException {
        instance().preloadInternal();
    }

    void preloadInternal() throws IOException {
        synchronized (records) {
            records.clear();
            recordIds.clear();
            dirty = false;
            if (!Files.exists(recordFile)) {
                return;
            }
            try (Reader reader = Files.newBufferedReader(recordFile, StandardCharsets.UTF_8)) {
                List<RoundRecord> loaded = GsonUtil.getGson().fromJson(reader, RECORD_LIST_TYPE);
                if (loaded == null) {
                    return;
                }
                // Stored oldest first; the deque wants newest first. Ignore duplicate ids.
                for (int i = loaded.size() - 1; i >= 0; i--) {
                    RoundRecord record = loaded.get(i);
                    if (record != null && recordIds.add(record.id())) {
                        records.addLast(record);
                        while (records.size() > MAX_RECORDS) {
                            recordIds.remove(records.removeLast().id());
                        }
                    }
                }
            }
        }
    }

    /** Re-reads the file after an import. */
    public static void reload() throws IOException {
        instance().preloadInternal();
    }

    public record TransferResult(int imported, String backupFile) {
    }

    /**
     * Validates, merges and commits an imported archive while holding the same lock as appends.
     * The backup callback runs after pending records have been flushed and before the target file
     * is replaced, so callers such as DataTransferService never write this service's file directly.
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
        synchronized (records) {
            List<RoundRecord> incoming = parseRecords(document);
            if (!flushInternal()) {
                throw new IOException("Failed to flush round records before import");
            }
            String backupFile;
            try {
                backupFile = backup.call();
            } catch (Exception e) {
                throw new IOException("Failed to back up round records before import", e);
            }
            List<RoundRecord> merged = merge ? mergeRecords(incoming) : incoming;
            if (merged.size() > MAX_RECORDS) {
                merged = new ArrayList<>(merged.subList(merged.size() - MAX_RECORDS, merged.size()));
            }
            writeAtomically(recordFile, merged);
            records.clear();
            recordIds.clear();
            for (int i = merged.size() - 1; i >= 0; i--) {
                RoundRecord record = merged.get(i);
                records.addLast(record);
                recordIds.add(record.id());
            }
            dirty = false;
            return new TransferResult(merged.size(), backupFile == null ? "" : backupFile);
        }
    }

    private static List<RoundRecord> parseRecords(String document) {
        JsonElement root = parseDocument(document);
        JsonArray array = requireArray(root, "Round records must be an array");
        Map<String, RoundRecord> unique = new LinkedHashMap<>();
        for (JsonElement element : array) {
            RoundRecord record = parseRecord(element);
            // A repeated stable id is one logical row; the last supplied payload wins.
            unique.put(record.id(), record);
        }
        return new ArrayList<>(unique.values());
    }

    private List<RoundRecord> mergeRecords(List<RoundRecord> incoming) {
        Map<String, RoundRecord> merged = new LinkedHashMap<>();
        incoming.forEach(record -> merged.put(record.id(), record));
        List<RoundRecord> currentOldestFirst = new ArrayList<>(records);
        Collections.reverse(currentOldestFirst);
        currentOldestFirst.forEach(record -> merged.putIfAbsent(record.id(), record));
        return new ArrayList<>(merged.values());
    }

    /** Strictly decodes one record, including records embedded in the points ledger. */
    public static RoundRecord parseRecord(JsonElement element) {
        JsonObject object = requireObject(element, "Round record must be an object");
        String id = requireString(requireField(object, "id"), "Round record id");
        String roomId = requireString(requireField(object, "room_id"), "Round record room_id");
        int chartId = requireInt(requireField(object, "chart_id"), "Round record chart_id");
        String chartName = requireString(requireField(object, "chart_name"), "Round record chart_name");
        long startedAt = requireLong(requireField(object, "started_at"), "Round record started_at");
        long finishedAt = requireLong(requireField(object, "finished_at"), "Round record finished_at");
        JsonArray results = requireArray(requireField(object, "results"), "Round record results");
        boolean aborted = object.has("aborted")
                ? requireBoolean(object.get("aborted"), "Round record aborted") : false;
        Set<Integer> playerIds = new HashSet<>();
        for (JsonElement resultElement : results) {
            JsonObject result = requireObject(resultElement, "Round result must be an object");
            int playerId = requireInt(requireField(result, "player_id"), "Round result player_id");
            requireString(requireField(result, "player_name"), "Round result player_name");
            int rank = requireInt(requireField(result, "rank"), "Round result rank");
            int score = requireInt(requireField(result, "score"), "Round result score");
            double accuracy = requireDouble(requireField(result, "accuracy"), "Round result accuracy");
            double std = requireDouble(requireField(result, "std"), "Round result std");
            int gainedPoints = requireInt(requireField(result, "gained_points"), "Round result gained_points");
            int totalPoints = requireInt(requireField(result, "total_points"), "Round result total_points");
            if (playerId <= 0 || rank <= 0 || score < 0 || gainedPoints < 0 || totalPoints < 0
                    || accuracy < 0 || accuracy > 1 || std < 0) {
                throw new IllegalArgumentException("Round result contains an illegal value");
            }
            if (!playerIds.add(playerId)) {
                throw new IllegalArgumentException("Duplicate player id in round record: " + playerId);
            }
        }
        RoundRecord record = GsonUtil.getGson().fromJson(object, RoundRecord.class);
        // Gson can allocate records without invoking their canonical constructor; rebuild once so
        // null checks and immutable result lists are enforced exactly as for runtime-created rows.
        record = new RoundRecord(record.id(), record.roomId(), record.chartId(), record.chartName(),
                record.startedAt(), record.finishedAt(), record.results(), aborted);
        validateRecord(record);
        return record;
    }

    public static void validateRecord(RoundRecord record) {
        Objects.requireNonNull(record, "record");
        if (record.id() == null || record.id().isBlank()
                || record.roomId() == null || record.roomId().isBlank()
                || record.chartId() <= 0 || record.chartName() == null
                || record.startedAt() < 0 || record.finishedAt() < record.startedAt()
                || record.results() == null) {
            throw new IllegalArgumentException("Round record contains an illegal or null value");
        }
        Set<Integer> playerIds = new HashSet<>();
        for (RoundRecord.PlayerResult result : record.results()) {
            if (result == null || result.playerId() <= 0 || result.playerName() == null
                    || result.rank() <= 0 || result.score() < 0
                    || !Double.isFinite(result.accuracy()) || result.accuracy() < 0 || result.accuracy() > 1
                    || !Double.isFinite(result.std()) || result.std() < 0
                    || result.gainedPoints() < 0 || result.totalPoints() < 0
                    || !playerIds.add(result.playerId())) {
                throw new IllegalArgumentException("Round record contains an illegal or duplicate result");
            }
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

    private static double requireDouble(JsonElement element, String field) {
        if (!isNumber(element)) {
            throw new IllegalArgumentException(field + " 必须是数字");
        }
        double value = element.getAsDouble();
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(field + " 必须是有限数字");
        }
        return value;
    }

    private static boolean isNumber(JsonElement element) {
        return element != null && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isNumber();
    }

    /** Unique, sortable id: a round finished later always compares greater. */
    public static String nextId(String roomId, long finishedAt) {
        return instance().nextIdInternal(roomId, finishedAt);
    }

    String nextIdInternal(String roomId, long finishedAt) {
        synchronized (records) {
            String id;
            do {
                id = roomId + "-" + finishedAt + "-" + sequence.incrementAndGet();
            } while (recordIds.contains(id));
            return id;
        }
    }

    /** Legacy append; delegates to the same idempotent operation. */
    public static void append(RoundRecord record) {
        instance().appendInternal(record);
    }

    /**
     * Appends only when {@code record.id()} is absent. Returns true when inserted and false for a
     * retry. Existing records are never replaced by a conflicting payload with the same id.
     */
    public static boolean appendIfAbsent(RoundRecord record) {
        return instance().appendInternal(record);
    }

    boolean appendInternal(RoundRecord record) {
        Objects.requireNonNull(record, "record");
        synchronized (records) {
            if (!recordIds.add(record.id())) {
                return false;
            }
            records.addFirst(record);
            while (records.size() > MAX_RECORDS) {
                recordIds.remove(records.removeLast().id());
            }
            dirty = true;
            return true;
        }
    }

    /** Newest first. {@code roomId} and {@code playerId} are optional filters. */
    public static List<RoundRecord> query(int limit, int offset, String roomId, Integer playerId) {
        return instance().queryInternal(limit, offset, roomId, playerId);
    }

    List<RoundRecord> queryInternal(int limit, int offset, String roomId, Integer playerId) {
        int safeLimit = Math.max(0, limit);
        int safeOffset = Math.max(0, offset);
        if (safeLimit == 0) {
            return List.of();
        }
        synchronized (records) {
            List<RoundRecord> matched = new ArrayList<>(Math.min(safeLimit, records.size()));
            int skipped = 0;
            for (RoundRecord record : records) {
                if (!matches(record, roomId, playerId)) {
                    continue;
                }
                if (skipped++ < safeOffset) {
                    continue;
                }
                matched.add(record);
                if (matched.size() == safeLimit) {
                    break;
                }
            }
            return List.copyOf(matched);
        }
    }

    /** Total after applying exactly the same filters as {@link #query}. */
    public static int count(String roomId, Integer playerId) {
        return instance().countInternal(roomId, playerId);
    }

    int countInternal(String roomId, Integer playerId) {
        synchronized (records) {
            int count = 0;
            for (RoundRecord record : records) {
                if (matches(record, roomId, playerId)) {
                    count++;
                }
            }
            return count;
        }
    }

    public static int count() {
        return size();
    }

    private static boolean matches(RoundRecord record, String roomId, Integer playerId) {
        return (roomId == null || roomId.equals(record.roomId()))
                && (playerId == null || record.results().stream()
                .anyMatch(result -> result.playerId() == playerId));
    }

    public static Optional<RoundRecord> find(String id) {
        return instance().findInternal(id);
    }

    Optional<RoundRecord> findInternal(String id) {
        if (id == null) {
            return Optional.empty();
        }
        synchronized (records) {
            return records.stream().filter(record -> record.id().equals(id)).findFirst();
        }
    }

    /** One player's rounds, newest first. */
    public static List<RoundRecord.PlayerRound> byPlayer(int playerId, int limit) {
        return instance().byPlayerInternal(playerId, limit);
    }

    List<RoundRecord.PlayerRound> byPlayerInternal(int playerId, int limit) {
        int safeLimit = Math.max(0, limit);
        if (safeLimit == 0) {
            return List.of();
        }
        synchronized (records) {
            List<RoundRecord.PlayerRound> rounds = new ArrayList<>(Math.min(safeLimit, records.size()));
            for (RoundRecord record : records) {
                record.results().stream()
                        .filter(result -> result.playerId() == playerId)
                        .findFirst()
                        .ifPresent(result -> rounds.add(new RoundRecord.PlayerRound(
                                record.id(), record.roomId(), record.chartId(), record.chartName(),
                                record.finishedAt(), result)));
                if (rounds.size() == safeLimit) {
                    break;
                }
            }
            return List.copyOf(rounds);
        }
    }

    public static int size() {
        return instance().sizeInternal();
    }

    int sizeInternal() {
        synchronized (records) {
            return records.size();
        }
    }

    public static void flush() {
        instance().flushInternal();
    }

    /** Flush result used by the points ledger before it marks a recovery record archived. */
    public static boolean flushSafely() {
        return instance().flushInternal();
    }

    boolean flushInternal() {
        synchronized (records) {
            if (!dirty) {
                return true;
            }
            List<RoundRecord> ordered = new ArrayList<>(records);
            Collections.reverse(ordered); // Oldest first on disk.
            try {
                writeAtomically(recordFile, ordered);
                dirty = false;
                return true;
            } catch (IOException e) {
                dirty = true;
                LOGGER.error("Failed to save round records", e);
                return false;
            }
        }
    }

    private void startAutoSave() {
        ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(
                ThreadFactoryCompat.THREAD_FACTORY_CREATOR.apply("Round-Record-Saver")
        );
        ExecutorServiceManager.registerService(saver);
        saver.scheduleWithFixedDelay(() -> {
            try {
                flushInternal();
            } catch (Exception e) {
                LOGGER.error("Failed to persist round records", e);
            }
        }, SAVE_INTERVAL_SECONDS, SAVE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private static void writeAtomically(Path target, Object value) throws IOException {
        Path parent = target.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, target.getFileName() + ".", ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary.toFile());
                 Writer writer = new OutputStreamWriter(output, StandardCharsets.UTF_8)) {
                GsonUtil.getGson().toJson(value, writer);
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

    private RoundRecordService() {
        throw new AssertionError();
    }
}
