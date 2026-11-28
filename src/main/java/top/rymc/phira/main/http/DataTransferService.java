package top.rymc.phira.main.http;

import com.google.gson.JsonElement;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import top.rymc.phira.main.Server;
import top.rymc.phira.main.game.point.PlayerPointService;
import top.rymc.phira.main.game.record.RoundRecordService;
import top.rymc.phira.main.game.room.chart.ChartPool;
import top.rymc.phira.main.game.room.chart.SubmissionService;
import top.rymc.phira.main.util.GsonUtil;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Import and export of every persisted data set.
 *
 * <p>Everything stored under {@code data/} is plain JSON, so files are moved as is rather than
 * through each service's own model: the exported shape is exactly what a restart would read.
 * Imports can either replace a file or merge into it, keyed by whatever identifies a row.
 */
public final class DataTransferService {

    private static final Path BACKUP_DIR = Path.of("data", "backups");
    /** Serializes complete transfer operations, including flush, backup, merge and commit. */
    private static final Object IMPORT_LOCK = new Object();
    /** Milliseconds, because two imports in the same second would otherwise collide. */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    /** Reject absurd uploads before they reach the parser. */
    private static final int MAX_IMPORT_BYTES = 64 * 1024 * 1024;

    public enum Kind {
        ADMINS("admins"),
        POOLS("pools"),
        POINTS("points"),
        RECORDS("records"),
        SUBMISSIONS("submissions");

        private final String key;

        Kind(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }

        public static Kind of(String value) {
            for (Kind kind : values()) {
                if (kind.key.equals(value)) {
                    return kind;
                }
            }
            return null;
        }

        private Path file() {
            return switch (this) {
                case ADMINS -> Path.of("data", "admins.json");
                case POOLS -> Path.of("data", "chart-pools.json");
                case POINTS -> Path.of("data", "player-points.json");
                case RECORDS -> Path.of("data", "round-records.json");
                case SUBMISSIONS -> Path.of("data", "submissions.json");
            };
        }

        /** Empty document used when nothing has been written yet. */
        private String emptyDocument() {
            return switch (this) {
                case ADMINS -> "[]";
                case POOLS -> "{\"pools\":[]}";
                case POINTS -> "{}";
                case RECORDS -> "[]";
                case SUBMISSIONS -> "{\"submissions\":[]}";
            };
        }
    }

    /** @return the stored document, or an empty one when the file does not exist yet */
    public static String exportJson(Kind kind) throws IOException {
        synchronized (IMPORT_LOCK) {
            flushBeforeTransfer(kind);
            Path file = kind.file();
            if (!Files.exists(file)) {
                return kind.emptyDocument();
            }
            return Files.readString(file);
        }
    }

    private static void flushBeforeTransfer(Kind kind) {
        switch (kind) {
            case POINTS -> PlayerPointService.flush();
            case RECORDS -> RoundRecordService.flush();
            default -> {
            }
        }
    }

    public record ImportResult(int imported, int total, String backupFile) {
    }

    private record AppliedImport(int imported, String backupFile) {
    }

    /**
     * Writes an imported document.
     *
     * @param merge keep existing rows and only add or overwrite the incoming ones
     */
    public static ImportResult importJson(Kind kind, String document, boolean merge) throws IOException {
        synchronized (IMPORT_LOCK) {
            return importJsonLocked(kind, document, merge);
        }
    }

    private static ImportResult importJsonLocked(Kind kind, String document, boolean merge) throws IOException {
        if (document == null || document.isBlank()) {
            throw new IllegalArgumentException("内容为空");
        }
        if (document.length() > MAX_IMPORT_BYTES
                || document.getBytes(StandardCharsets.UTF_8).length > MAX_IMPORT_BYTES) {
            throw new IllegalArgumentException("内容过大");
        }

        JsonElement parsed = parseDocument(document);
        validate(kind, parsed);
        AppliedImport applied = switch (kind) {
            case ADMINS -> {
                AdminService.TransferResult result =
                        AdminService.importJson(document, merge, () -> backup(kind));
                yield new AppliedImport(result.imported(), result.backupFile());
            }
            case POOLS -> {
                ChartPool.TransferResult result =
                        ChartPool.importJson(document, merge, () -> backup(kind));
                yield new AppliedImport(result.imported(), result.backupFile());
            }
            case POINTS -> {
                PlayerPointService.TransferResult result =
                        PlayerPointService.importJson(document, merge, () -> backup(kind));
                yield new AppliedImport(result.imported(), result.backupFile());
            }
            case RECORDS -> {
                RoundRecordService.TransferResult result =
                        RoundRecordService.importJson(document, merge, () -> backup(kind));
                yield new AppliedImport(result.imported(), result.backupFile());
            }
            case SUBMISSIONS -> {
                SubmissionService.TransferResult result =
                        SubmissionService.importJson(document, merge, () -> backup(kind));
                yield new AppliedImport(result.imported(), result.backupFile());
            }
        };

        Server.getLogger().info("Imported {} ({} rows, merge={}), previous copy at {}",
                kind.key(), applied.imported(), merge, applied.backupFile());
        return new ImportResult(applied.imported(), applied.imported(), applied.backupFile());
    }

    /** Rejects a document whose shape does not match what the data set expects. */
    private static void validate(Kind kind, JsonElement root) {
        if (root == null || root.isJsonNull()) {
            throw new IllegalArgumentException("不是有效的 JSON");
        }
        if (!root.isJsonArray() && !root.isJsonObject()) {
            throw new IllegalArgumentException("JSON 顶层必须是对象或数组");
        }

        switch (kind) {
            case ADMINS, RECORDS -> {
                if (!root.isJsonArray()) {
                    throw new IllegalArgumentException(kind.key() + " 应为数组");
                }
            }
            case POOLS -> requireArrayField(root, "pools");
            case SUBMISSIONS -> requireArrayField(root, "submissions");
            case POINTS -> {
                if (!root.isJsonObject()) {
                    throw new IllegalArgumentException("玩家积分应为对象（用户 ID 到积分）");
                }
            }
        }
    }

    private static void requireArrayField(JsonElement root, String field) {
        if (!root.isJsonObject() || !root.getAsJsonObject().has(field)
                || !root.getAsJsonObject().get(field).isJsonArray()) {
            throw new IllegalArgumentException("缺少数组字段 " + field);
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

    /** Copies the current file aside so a bad import can be undone. */
    private static String backup(Kind kind) throws IOException {
        Path file = kind.file();
        if (!Files.exists(file)) {
            return "";
        }
        Files.createDirectories(BACKUP_DIR);
        // Never overwrite an earlier backup: collisions would silently lose the older copy.
        Path target;
        do {
            target = BACKUP_DIR.resolve(kind.key() + "-" + LocalDateTime.now().format(STAMP) + ".json");
        } while (Files.exists(target));
        Files.copy(file, target);
        return target.toString();
    }

    /** Files available to restore, newest first. */
    public static java.util.List<String> listBackups(Kind kind) throws IOException {
        if (!Files.exists(BACKUP_DIR)) {
            return java.util.List.of();
        }
        try (java.util.stream.Stream<Path> files = Files.list(BACKUP_DIR)) {
            return files
                    .filter(path -> path.getFileName().toString().startsWith(kind.key() + "-"))
                    .map(path -> path.getFileName().toString())
                    .sorted(java.util.Comparator.reverseOrder())
                    .toList();
        }
    }

    /** Restores a previously written backup. */
    public static ImportResult restore(Kind kind, String backupName) throws IOException {
        synchronized (IMPORT_LOCK) {
            Path source = BACKUP_DIR.resolve(Path.of(backupName).getFileName().toString());
            if (!Files.exists(source) || !backupName.startsWith(kind.key() + "-")) {
                throw new IllegalArgumentException("备份不存在");
            }
            return importJson(kind, Files.readString(source), false);
        }
    }

    private DataTransferService() {
    }
}
