package top.rymc.phira.main.game.room.chart;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import top.rymc.phira.main.Server;
import top.rymc.phira.main.util.GsonUtil;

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
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Player chart submissions for pools that opted in.
 *
 * <p>Entries are keyed by pool and chart, not by player: several people may back the
 * same chart, and the reviewers see one row listing everyone who asked for it. A player
 * may only back a given chart in a given pool once, which is what keeps the list clean.
 *
 * <p>State lives in {@code data/submissions.json}.
 */
public final class SubmissionService {

    private static final Path DEFAULT_FILE = Path.of("data", "submissions.json");
    private static final Type TYPE = new TypeToken<Store>() {
    }.getType();
    /** Per pool and chart, so a flood of submissions cannot grow the file without bound. */
    private static final int MAX_SUBMITTERS = 200;

    private static final class DefaultHolder {
        private static final SubmissionService INSTANCE = new SubmissionService(DEFAULT_FILE, true);
    }

    private final Path file;
    private final Map<String, Submission> entries = new ConcurrentHashMap<>();

    /** Isolated owner used by import tests. */
    SubmissionService(Path file, boolean preload) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath();
        if (preload) {
            preloadInternal();
        }
    }

    private static SubmissionService instance() {
        return DefaultHolder.INSTANCE;
    }

    public enum Status {
        PENDING, APPROVED, REJECTED
    }

    private static String key(int poolId, int chartId) {
        return poolId + ":" + chartId;
    }

    /** One player backing a chart. Name is denormalised so review does not need Phira calls. */
    public record Submitter(int userId, String name, OffsetDateTime at) {
    }

    public static final class Submission {
        private int poolId;
        private int chartId;
        private Status status = Status.PENDING;
        private List<Submitter> submitters = new ArrayList<>();
        private OffsetDateTime createdAt;
        private OffsetDateTime reviewedAt;
        private Integer reviewerId;
        private String reason;
    }

    /** Snapshot handed to the API layer. */
    public record View(int poolId, int chartId, Status status, List<Submitter> submitters,
                       OffsetDateTime createdAt, OffsetDateTime reviewedAt, Integer reviewerId, String reason) {
    }

    private static final class Store {
        private List<Submission> submissions = new ArrayList<>();
    }

    private SubmissionService() {
        throw new AssertionError();
    }

    public static void preload() {
        instance().preloadInternal();
    }

    synchronized void preloadInternal() {
        // Cleared first: an import may have removed rows, and stale ones would otherwise survive.
        entries.clear();
        if (!Files.exists(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Store store = GsonUtil.getGson().fromJson(reader, TYPE);
            if (store != null && store.submissions != null) {
                for (Submission entry : store.submissions) {
                    if (entry != null && entry.submitters == null) {
                        entry.submitters = new ArrayList<>();
                    }
                    entries.put(key(entry.poolId, entry.chartId), entry);
                }
            }
        } catch (Exception e) {
            entries.clear();
            Server.getLogger().warn("Submission store is unreadable ({}), starting empty", e.getMessage());
        }
    }

    /**
     * Registers interest in several charts at once.
     *
     * @return per chart outcome, in the order they were requested
     */
    public static synchronized List<Result> submit(int poolId, List<Integer> chartIds, int userId, String name) {
        return instance().submitInternal(poolId, chartIds, userId, name);
    }

    synchronized List<Result> submitInternal(int poolId, List<Integer> chartIds, int userId, String name) {
        List<Result> results = new ArrayList<>();
        boolean changed = false;
        for (int chartId : chartIds) {
            String key = key(poolId, chartId);
            Submission entry = entries.get(key);
            if (entry == null) {
                entry = new Submission();
                entry.poolId = poolId;
                entry.chartId = chartId;
                entry.createdAt = OffsetDateTime.now();
                entries.put(key, entry);
            }
            if (entry.status == Status.APPROVED) {
                results.add(new Result(chartId, false, "已经在该谱池里了"));
                continue;
            }
            if (hasSubmitted(entry, userId)) {
                results.add(new Result(chartId, false, "你已经投过这张谱面"));
                continue;
            }
            if (entry.submitters.size() >= MAX_SUBMITTERS) {
                results.add(new Result(chartId, false, "这张谱面的投稿人数已达上限"));
                continue;
            }
            entry.submitters.add(new Submitter(userId, name, OffsetDateTime.now()));
            entry.status = Status.PENDING;
            results.add(new Result(chartId, true, null));
            changed = true;
        }
        if (changed) {
            saveInternal();
        }
        return results;
    }

    public record Result(int chartId, boolean accepted, String reason) {
    }

    /** Withdraws this player's support for a chart. Empty entries are dropped. */
    public static synchronized boolean withdraw(int poolId, int chartId, int userId) {
        return instance().withdrawInternal(poolId, chartId, userId);
    }

    synchronized boolean withdrawInternal(int poolId, int chartId, int userId) {
        Submission entry = entries.get(key(poolId, chartId));
        if (entry == null || entry.status == Status.APPROVED) {
            return false;
        }
        boolean removed = entry.submitters.removeIf(submitter -> submitter.userId() == userId);
        if (!removed) {
            return false;
        }
        if (entry.submitters.isEmpty()) {
            entries.remove(key(poolId, chartId));
        }
        saveInternal();
        return true;
    }

    /** Reviewers decide; approving also lands the chart in the pool. */
    public static synchronized boolean review(int poolId, int chartId, boolean approve, int reviewerId, String reason) {
        return instance().reviewInternal(poolId, chartId, approve, reviewerId, reason);
    }

    synchronized boolean reviewInternal(int poolId, int chartId, boolean approve, int reviewerId, String reason) {
        Submission entry = entries.get(key(poolId, chartId));
        if (entry == null) {
            return false;
        }
        entry.status = approve ? Status.APPROVED : Status.REJECTED;
        entry.reviewedAt = OffsetDateTime.now();
        entry.reviewerId = reviewerId;
        entry.reason = reason;
        saveInternal();
        return true;
    }

    public static synchronized List<View> listByPool(int poolId, Status status) {
        return instance().listByPoolInternal(poolId, status);
    }

    synchronized List<View> listByPoolInternal(int poolId, Status status) {
        return entries.values().stream()
                .filter(entry -> entry.poolId == poolId)
                .filter(entry -> status == null || entry.status == status)
                .sorted(Comparator.comparingInt((Submission entry) -> entry.chartId))
                .map(SubmissionService::view)
                .toList();
    }

    /** Pending entries across every pool, newest backing first. */
    public static synchronized List<View> listPending() {
        return instance().listPendingInternal();
    }

    synchronized List<View> listPendingInternal() {
        return entries.values().stream()
                .filter(entry -> entry.status == Status.PENDING)
                .sorted(Comparator.comparing((Submission entry) -> entry.createdAt,
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .map(SubmissionService::view)
                .toList();
    }

    /** Charts this player backed, across all pools. */
    public static synchronized List<View> listBySubmitter(int userId) {
        return instance().listBySubmitterInternal(userId);
    }

    synchronized List<View> listBySubmitterInternal(int userId) {
        return entries.values().stream()
                .filter(entry -> hasSubmitted(entry, userId))
                .sorted(Comparator.comparing((Submission entry) -> entry.createdAt,
                        Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .map(SubmissionService::view)
                .toList();
    }

    public record TransferResult(int imported, String backupFile) {
    }

    /**
     * Validates, merges and commits submissions under the submission lock. A row is replaced as a
     * whole by an incoming row with the same {@code poolId + chartId}, preserving that row's own
     * submitters, review status and metadata rather than concatenating submitter lists.
     */
    public static TransferResult importJson(String document, boolean merge,
                                            Callable<String> backup) throws IOException {
        return instance().importJsonInternal(document, merge, backup);
    }

    synchronized TransferResult importJsonInternal(String document, boolean merge,
                                                   Callable<String> backup) throws IOException {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(backup, "backup");
        if (document.isBlank()) {
            throw new IllegalArgumentException("内容为空");
        }
        Map<String, Submission> incoming = parseSubmissions(document);
        Store flushed = new Store();
        flushed.submissions = sortedSubmissions(entries.values());
        writeAtomically(file, flushed); // Regular mutations save eagerly; flush before the backup.
        String backupFile;
        try {
            backupFile = backup.call();
        } catch (Exception e) {
            throw new IOException("Failed to back up submissions before import", e);
        }
        Map<String, Submission> updated = merge ? new LinkedHashMap<>(entries) : new LinkedHashMap<>();
        updated.putAll(incoming);
        Store store = new Store();
        store.submissions = sortedSubmissions(updated.values());
        writeAtomically(file, store);
        entries.clear();
        entries.putAll(updated);
        return new TransferResult(updated.size(), backupFile == null ? "" : backupFile);
    }

    private static Map<String, Submission> parseSubmissions(String document) {
        JsonElement root = parseDocument(document);
        JsonObject object = requireObject(root, "投稿数据必须是对象");
        requireOnlyFields(object, "submissions");
        JsonArray array = requireArray(requireField(object, "submissions"), "submissions");
        Map<String, Submission> parsed = new LinkedHashMap<>();
        for (JsonElement element : array) {
            Submission submission = parseSubmission(element);
            // The existing store also resolves repeated composite keys to the last supplied row.
            parsed.put(key(submission.poolId, submission.chartId), submission);
        }
        return parsed;
    }

    private static Submission parseSubmission(JsonElement element) {
        JsonObject object = requireObject(element, "投稿条目必须是对象");
        requireOnlyFields(object, "pool_id", "chart_id", "status", "submitters",
                "created_at", "reviewed_at", "reviewer_id", "reason");
        int poolId = requirePositiveInt(requireField(object, "pool_id"), "pool_id");
        int chartId = requirePositiveInt(requireField(object, "chart_id"), "chart_id");
        Status status = object.has("status")
                ? parseStatus(requireField(object, "status")) : Status.PENDING;
        List<Submitter> submitters = new ArrayList<>();
        if (object.has("submitters")) {
            JsonArray array = requireArray(object.get("submitters"), "submitters");
            if (array.size() > MAX_SUBMITTERS) {
                throw new IllegalArgumentException("投稿人数超过上限");
            }
            Set<Integer> userIds = new java.util.HashSet<>();
            for (JsonElement submitterElement : array) {
                JsonObject submitterObject = requireObject(submitterElement, "投稿人必须是对象");
                requireOnlyFields(submitterObject, "user_id", "name", "at");
                int userId = requirePositiveInt(requireField(submitterObject, "user_id"), "user_id");
                String name = requireString(requireField(submitterObject, "name"), "name");
                OffsetDateTime at = parseDateTime(requireField(submitterObject, "at"), "at");
                if (!userIds.add(userId)) {
                    throw new IllegalArgumentException("投稿人 ID 重复: " + userId);
                }
                submitters.add(new Submitter(userId, name, at));
            }
        }
        OffsetDateTime createdAt = object.has("created_at")
                ? parseNullableDateTime(object.get("created_at"), "created_at") : null;
        OffsetDateTime reviewedAt = object.has("reviewed_at")
                ? parseNullableDateTime(object.get("reviewed_at"), "reviewed_at") : null;
        Integer reviewerId = null;
        if (object.has("reviewer_id") && !object.get("reviewer_id").isJsonNull()) {
            reviewerId = requirePositiveInt(object.get("reviewer_id"), "reviewer_id");
        }
        String reason = null;
        if (object.has("reason") && !object.get("reason").isJsonNull()) {
            reason = requireString(object.get("reason"), "reason");
        }

        Submission submission = new Submission();
        submission.poolId = poolId;
        submission.chartId = chartId;
        submission.status = status;
        submission.submitters = submitters;
        submission.createdAt = createdAt;
        submission.reviewedAt = reviewedAt;
        submission.reviewerId = reviewerId;
        submission.reason = reason;
        return submission;
    }

    private static Status parseStatus(JsonElement element) {
        String value = requireString(element, "status");
        try {
            return Status.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("非法投稿状态: " + value, e);
        }
    }

    private static OffsetDateTime parseNullableDateTime(JsonElement element, String field) {
        return element == null || element.isJsonNull() ? null : parseDateTime(element, field);
    }

    private static OffsetDateTime parseDateTime(JsonElement element, String field) {
        String value = requireString(element, field);
        try {
            return OffsetDateTime.parse(value);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException(field + " 必须是合法时间", e);
        }
    }

    private static List<Submission> sortedSubmissions(Iterable<Submission> values) {
        return java.util.stream.StreamSupport.stream(values.spliterator(), false)
                .sorted(Comparator.comparingInt((Submission entry) -> entry.poolId)
                        .thenComparingInt(entry -> entry.chartId))
                .toList();
    }

    private static boolean hasSubmitted(Submission entry, int userId) {
        return entry.submitters.stream().anyMatch(submitter -> submitter.userId() == userId);
    }

    private static View view(Submission entry) {
        return new View(entry.poolId, entry.chartId, entry.status, List.copyOf(entry.submitters),
                entry.createdAt, entry.reviewedAt, entry.reviewerId, entry.reason);
    }

    private void saveInternal() {
        try {
            Store store = new Store();
            store.submissions = sortedSubmissions(entries.values());
            writeAtomically(file, store);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to save submissions", e);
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

    private static int requirePositiveInt(JsonElement element, String field) {
        if (!isNumber(element)) {
            throw new IllegalArgumentException(field + " 必须是正整数");
        }
        try {
            int value = element.getAsBigDecimal().intValueExact();
            if (value <= 0) {
                throw new IllegalArgumentException(field + " 必须是正整数");
            }
            return value;
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException(field + " 必须是正整数", e);
        }
    }

    private static boolean isNumber(JsonElement element) {
        return element != null && element.isJsonPrimitive()
                && element.getAsJsonPrimitive().isNumber();
    }

    /** Never truncate a live file: force a sibling temporary file, then atomically replace. */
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
                // A stale temp file is harmless after a completed commit.
            }
        }
    }
}
