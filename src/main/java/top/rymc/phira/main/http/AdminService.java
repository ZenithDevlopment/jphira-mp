package top.rymc.phira.main.http;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 管理员名单。由独立配置文件 data/admins.json 决定（正整数数组，即 Phira 用户 ID）。
 * 文件不存在时自动创建为空列表。
 */
public final class AdminService {

    private static final Path DEFAULT_ADMIN_FILE = Path.of("data", "admins.json");

    private static final class DefaultHolder {
        private static final AdminService INSTANCE = new AdminService(DEFAULT_ADMIN_FILE);
    }

    private final Path adminFile;
    private final Object lock = new Object();
    private final Set<Integer> adminIds = ConcurrentHashMap.newKeySet();

    /** Isolated owner used by import tests. */
    AdminService(Path adminFile) {
        this.adminFile = Objects.requireNonNull(adminFile, "adminFile").toAbsolutePath();
        synchronized (lock) {
            loadInternal();
        }
    }

    private static AdminService instance() {
        return DefaultHolder.INSTANCE;
    }

    private AdminService() {
        throw new AssertionError();
    }

    public static boolean isAdmin(int userId) {
        return instance().isAdminInternal(userId);
    }

    boolean isAdminInternal(int userId) {
        synchronized (lock) {
            return adminIds.contains(userId);
        }
    }

    public static List<Integer> getAdmins() {
        return instance().getAdminsInternal();
    }

    List<Integer> getAdminsInternal() {
        synchronized (lock) {
            return adminIds.stream().sorted().toList();
        }
    }

    public static boolean addAdmin(int userId) {
        return instance().addAdminInternal(userId);
    }

    boolean addAdminInternal(int userId) {
        synchronized (lock) {
            if (!adminIds.add(userId)) {
                return false;
            }
            Set<Integer> updated = new TreeSet<>(adminIds);
            try {
                writeAtomically(adminFile, new ArrayList<>(updated));
            } catch (IOException e) {
                adminIds.remove(userId);
                throw new IllegalStateException("Failed to save admin list", e);
            }
            return true;
        }
    }

    public static boolean removeAdmin(int userId) {
        return instance().removeAdminInternal(userId);
    }

    boolean removeAdminInternal(int userId) {
        synchronized (lock) {
            if (!adminIds.remove(userId)) {
                return false;
            }
            Set<Integer> updated = new TreeSet<>(adminIds);
            try {
                writeAtomically(adminFile, new ArrayList<>(updated));
            } catch (IOException e) {
                adminIds.add(userId);
                throw new IllegalStateException("Failed to save admin list", e);
            }
            return true;
        }
    }

    /** Re-reads the file for startup compatibility; imports do not use this method. */
    public static synchronized void reload() {
        instance().reloadInternal();
    }

    void reloadInternal() {
        synchronized (lock) {
            loadInternal();
        }
    }

    public record TransferResult(int imported, String backupFile) {
    }

    /**
     * Strictly validates and commits an admin list while holding the same lock as all mutations.
     * The backup sees the flushed current state and runs before the atomic replacement.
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
            Set<Integer> incoming = parseAdmins(document);
            if (!flushInternal()) {
                throw new IOException("Failed to flush admin list before import");
            }
            String backupFile;
            try {
                backupFile = backup.call();
            } catch (Exception e) {
                throw new IOException("Failed to back up admin list before import", e);
            }
            Set<Integer> updated = merge ? new TreeSet<>(adminIds) : new TreeSet<>();
            updated.addAll(incoming);
            List<Integer> committed = new ArrayList<>(updated);
            writeAtomically(adminFile, committed);
            adminIds.clear();
            adminIds.addAll(updated);
            return new TransferResult(updated.size(), backupFile == null ? "" : backupFile);
        }
    }

    private void loadInternal() {
        if (!Files.exists(adminFile)) {
            try {
                writeAtomically(adminFile, List.of());
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create admin list", e);
            }
            return;
        }

        // Parse into a temporary set first: a corrupt file must not wipe the current list.
        Set<Integer> loaded = ConcurrentHashMap.newKeySet();
        try (Reader reader = Files.newBufferedReader(adminFile, StandardCharsets.UTF_8)) {
            Integer[] ids = GsonUtil.getGson().fromJson(reader, Integer[].class);
            if (ids != null) {
                for (int id : ids) {
                    loaded.add(id);
                }
            }
        } catch (RuntimeException e) {
            Server.getLogger().error("admins.json is unreadable, keeping the current admin list", e);
            return;
        } catch (IOException e) {
            throw new IllegalStateException("Failed to load admin list", e);
        }

        adminIds.clear();
        adminIds.addAll(loaded);
    }

    /** Regular mutations commit eagerly; imports still explicitly flush before taking a backup. */
    public static void flush() {
        instance().flushInternal();
    }

    boolean flushInternal() {
        synchronized (lock) {
            try {
                writeAtomically(adminFile, new ArrayList<>(new TreeSet<>(adminIds)));
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    private static Set<Integer> parseAdmins(String document) {
        JsonElement root = parseDocument(document);
        if (root == null || !root.isJsonArray()) {
            throw new IllegalArgumentException("管理员名单必须是数组");
        }
        Set<Integer> ids = new LinkedHashSet<>();
        for (JsonElement element : root.getAsJsonArray()) {
            if (element == null || !element.isJsonPrimitive()
                    || !element.getAsJsonPrimitive().isNumber()) {
                throw new IllegalArgumentException("管理员 ID 必须是正整数");
            }
            int id;
            try {
                id = element.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                throw new IllegalArgumentException("管理员 ID 必须是正整数", e);
            }
            if (id <= 0) {
                throw new IllegalArgumentException("管理员 ID 必须是正整数");
            }
            ids.add(id);
        }
        return ids;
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
