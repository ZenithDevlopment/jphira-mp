package top.rymc.phira.main.game.room.chart;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import top.rymc.phira.main.Server;
import top.rymc.phira.main.data.ChartInfo;
import top.rymc.phira.main.util.GsonUtil;
import top.rymc.phira.main.util.PhiraFetcher;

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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 全局谱面池定义与 ChartInfo 缓存。
 *
 * 只负责：
 * - pool 定义（chart-pools.json，存 id / favorite_id / chart_ids / default）
 * - ChartInfo 持久化缓存（chart-info-cache.json）与预拉取
 * - 池定义的新增/删除/修改
 *
 * 运行时状态（当前池、pending、轮次计数、favorite 覆盖等）由每个房间自己的 {@link RoomChartPool} 维护，
 * 房间创建时固化池列表，之后不受全局定义变化影响；服务重启后房间不保留，运行时状态不持久化。
 */
public final class ChartPool {

    private static final Path DEFAULT_POOL_FILE = Path.of("data", "chart-pools.json");
    private static final Path DEFAULT_CACHE_FILE = Path.of("data", "chart-info-cache.json");
    private static final int[][] DEFAULT_POOL_CHART_IDS = {
            {30474, 42058},
            {33530, 52087}
    };
    /** Order step for auto-appended pools, leaving room for manual insertion. */
    private static final int ORDER_STEP = 10;
    /** A single generate call will not create more pools than this. */
    private static final int MAX_GENERATED_POOLS = 200;
    /** A single batch add will not fetch more charts than this. */
    public static final int MAX_BATCH_CHARTS = 500;
    /** A single batch create will not make more empty pools than this. */
    private static final int MAX_BATCH_POOLS = 50;

    private static final Type CHART_CACHE_TYPE = new TypeToken<Map<Integer, ChartInfo>>() {
    }.getType();

    private static final class DefaultHolder {
        private static final ChartPool INSTANCE = new ChartPool(DEFAULT_POOL_FILE, DEFAULT_CACHE_FILE, false);
    }

    private final Path poolFile;
    private final Path cacheFile;
    private final Map<Integer, ChartInfo> chartInfos = new ConcurrentHashMap<>();
    private List<PoolDefinition> pools = new ArrayList<>();

    /** Isolated owner used by import tests; it never preloads chart metadata or uses the network. */
    ChartPool(Path poolFile, Path cacheFile, boolean preload) {
        this.poolFile = Objects.requireNonNull(poolFile, "poolFile").toAbsolutePath();
        this.cacheFile = Objects.requireNonNull(cacheFile, "cacheFile").toAbsolutePath();
        if (preload) {
            try {
                preloadInternal();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to preload chart pools", e);
            }
        }
    }

    private static ChartPool instance() {
        return DefaultHolder.INSTANCE;
    }

    private ChartPool() {
        throw new AssertionError();
    }

    public static void preload() throws IOException {
        instance().preloadInternal();
    }

    public static List<PoolSnapshot> listPools() {
        return instance().listPoolsInternal();
    }

    public static List<PoolSnapshot> getDefaultPools() {
        return instance().getDefaultPoolsInternal();
    }

    public static PoolSnapshot findPool(int poolId) {
        return instance().findPoolInternal(poolId);
    }

    public static List<PoolSnapshot> resolvePools(List<Integer> poolIds) {
        return instance().resolvePoolsInternal(poolIds);
    }

    public static void addPool(int poolId, List<Integer> chartIds) throws IOException {
        instance().addPoolInternal(poolId, chartIds);
    }

    public static void addPool(int poolId, List<Integer> chartIds, PoolCategory category,
                               Integer sizeLimit, Integer roundsPerStay) throws IOException {
        instance().addPoolInternal(poolId, chartIds, category, sizeLimit, roundsPerStay);
    }

    public static void removePool(int poolId) {
        instance().removePoolInternal(poolId);
    }

    public static void addChart(int poolId, int chartId) throws IOException {
        instance().addChartInternal(poolId, chartId);
    }

    public static int addCharts(int poolId, List<Integer> chartIds) throws IOException {
        return instance().addChartsInternal(poolId, chartIds);
    }

    public static void removeChart(int poolId, int chartId) {
        instance().removeChartInternal(poolId, chartId);
    }

    public static void setFavoriteId(int poolId, Integer favoriteId) {
        instance().setFavoriteIdInternal(poolId, favoriteId);
    }

    public static void setDefaultFlag(int poolId, boolean defaultFlag) {
        instance().setDefaultFlagInternal(poolId, defaultFlag);
    }

    public static void updatePool(int poolId, PoolCategory category, Integer sizeLimit,
                                  Integer roundsPerStay, Integer order, Boolean submissionOpen) {
        instance().updatePoolInternal(poolId, category, sizeLimit, roundsPerStay, order, submissionOpen);
    }

    public static ChartInfo getChartInfo(int chartId) {
        return instance().getChartInfoInternal(chartId);
    }

    public static List<Integer> generatePools(ScreeningRule rule, int sizeLimit, Integer roundsPerStay)
            throws IOException {
        return instance().generatePoolsInternal(rule, sizeLimit, roundsPerStay);
    }

    public static List<Integer> createEmptyPools(int count, PoolCategory category,
                                                 Integer sizeLimit, Integer roundsPerStay) {
        return instance().createEmptyPoolsInternal(count, category, sizeLimit, roundsPerStay);
    }

    public static List<Integer> poolIdsByCategory(PoolCategory category) {
        return instance().poolIdsByCategoryInternal(category);
    }

    public static boolean isSubmissionOpen(int poolId) {
        return instance().isSubmissionOpenInternal(poolId);
    }

    public static List<PoolSnapshot> listOpenForSubmission() {
        return instance().listOpenForSubmissionInternal();
    }

    public synchronized void preloadInternal() throws IOException {
        loadPoolsOnlyInternal();
        loadCache();
        for (int id : getAllChartIds()) {
            loadChartInfo(id);
        }
        saveCache();
        savePools();
    }

    synchronized void loadPoolsOnlyInternal() throws IOException {
        Files.createDirectories(poolFile.getParent());
        loadOrCreatePools();
        normalizePools();
        validatePools();
    }

    public synchronized List<PoolSnapshot> listPoolsInternal() {
        return sortedPools().stream()
                .map(ChartPool::snapshotOf)
                .toList();
    }

    /**
     * 所有默认启用（default=true）的 pool 快照，按 id 排序。用于玩家创建房间时的固化池列表。
     */
    public synchronized List<PoolSnapshot> getDefaultPoolsInternal() {
        return sortedPools().stream()
                .filter(pool -> pool.defaultFlag && !pool.chartIds.isEmpty())
                .map(ChartPool::snapshotOf)
                .toList();
    }

    /**
     * 查找全局 pool 定义快照，不存在返回 null。
     */
    public synchronized PoolSnapshot findPoolInternal(int poolId) {
        PoolDefinition pool = findPoolDefinition(poolId);
        return pool == null ? null : snapshotOf(pool);
    }

    /**
     * Resolve pool ids into non-empty snapshots, preserving the requested order.
     * Unknown and empty pools are skipped so that staged pools never reach a room.
     */
    public synchronized List<PoolSnapshot> resolvePoolsInternal(List<Integer> poolIds) {
        List<PoolSnapshot> resolved = new ArrayList<>();
        for (int poolId : distinct(poolIds)) {
            PoolDefinition pool = findPoolDefinition(poolId);
            if (pool == null || pool.chartIds.isEmpty()) {
                continue;
            }
            resolved.add(snapshotOf(pool));
        }
        return List.copyOf(resolved);
    }

    public synchronized void addPoolInternal(int poolId, List<Integer> chartIds) throws IOException {
        addPoolInternal(poolId, chartIds, PoolCategory.MANUAL, null, null);
    }

    /**
     * Create a pool. Empty {@code chartIds} is allowed so that pools can be staged
     * before charts are picked in the web manager.
     */
    public synchronized void addPoolInternal(int poolId, List<Integer> chartIds, PoolCategory category,
                                            Integer sizeLimit, Integer roundsPerStay) throws IOException {
        if (findPoolDefinition(poolId) != null) {
            throw new IllegalArgumentException("Pool already exists: " + poolId);
        }

        List<Integer> distinctChartIds = distinct(chartIds);
        for (int chartId : distinctChartIds) {
            loadChartInfo(chartId);
        }

        PoolDefinition pool = new PoolDefinition(poolId, null, false, distinctChartIds);
        pool.category = category == null ? PoolCategory.MANUAL : category;
        pool.sizeLimit = sizeLimit;
        pool.roundsPerStay = roundsPerStay;
        pool.order = nextOrder();
        pools.add(pool);
        saveCache();
        savePools();
    }

    public synchronized void removePoolInternal(int poolId) {
        PoolDefinition pool = requirePool(poolId);
        if (pools.size() == 1) {
            throw new IllegalArgumentException("Cannot remove the last pool");
        }
        if (pool.defaultFlag && countDefaultPools() == 1) {
            throw new IllegalArgumentException("Cannot remove the last default pool");
        }

        pools.remove(pool);
        validatePools();
        savePoolsUnchecked();
    }

    public synchronized void addChartInternal(int poolId, int chartId) throws IOException {
        addChartsInternal(poolId, List.of(chartId));
    }

    /**
     * Add many charts at once, persisting a single time.
     *
     * @return how many charts were actually appended
     */
    public synchronized int addChartsInternal(int poolId, List<Integer> chartIds) throws IOException {
        PoolDefinition pool = requirePool(poolId);
        List<Integer> distinctIds = distinct(chartIds);
        // Each unknown chart costs a network fetch, so a single batch is bounded.
        if (distinctIds.size() > MAX_BATCH_CHARTS) {
            throw new IllegalArgumentException("Too many charts in one batch: " + distinctIds.size()
                    + " (max " + MAX_BATCH_CHARTS + ")");
        }
        int added = 0;
        for (int chartId : distinctIds) {
            ChartInfo info = loadChartInfo(chartId);
            if (pool.chartIds.contains(info.getId())) {
                continue;
            }
            pool.chartIds.add(info.getId());
            added++;
        }
        if (added > 0) {
            saveCache();
            savePools();
        }
        return added;
    }

    public synchronized void removeChartInternal(int poolId, int chartId) {
        PoolDefinition pool = requirePool(poolId);
        if (!pool.chartIds.contains(chartId)) {
            return;
        }

        pool.chartIds.remove(Integer.valueOf(chartId));
        savePoolsUnchecked();
    }

    public synchronized void setFavoriteIdInternal(int poolId, Integer favoriteId) {
        PoolDefinition pool = requirePool(poolId);
        pool.favoriteId = favoriteId;
        savePoolsUnchecked();
    }

    public synchronized void setDefaultFlagInternal(int poolId, boolean defaultFlag) {
        PoolDefinition pool = requirePool(poolId);
        if (pool.defaultFlag == defaultFlag) {
            return;
        }
        pool.defaultFlag = defaultFlag;
        savePoolsUnchecked();
    }

    /**
     * Update pool metadata. A null argument keeps the current value, while a negative
     * number resets that field to its default.
     */
    public synchronized void updatePoolInternal(int poolId, PoolCategory category, Integer sizeLimit,
                                                Integer roundsPerStay, Integer order, Boolean submissionOpen) {
        PoolDefinition pool = requirePool(poolId);
        if (category != null) {
            pool.category = category;
        }
        pool.sizeLimit = sizeLimit == null ? pool.sizeLimit : resetIfNegative(sizeLimit);
        pool.roundsPerStay = roundsPerStay == null ? pool.roundsPerStay : resetIfNegative(roundsPerStay);
        if (order != null) {
            pool.order = Math.max(0, order);
        }
        if (submissionOpen != null) {
            pool.submissionOpen = submissionOpen;
        }
        savePoolsUnchecked();
    }

    private static Integer resetIfNegative(int value) {
        return value < 0 ? null : value;
    }

    public ChartInfo getChartInfoInternal(int chartId) {
        return requireChartInfo(chartId);
    }

    public static boolean contains(int chartId, List<ChartInfo> pool) {
        return pool.stream().anyMatch(chart -> chart.getId() == chartId);
    }

    private void loadOrCreatePools() throws IOException {
        if (Files.exists(poolFile)) {
            try (Reader reader = Files.newBufferedReader(poolFile)) {
                PoolConfig config = GsonUtil.getGson().fromJson(reader, PoolConfig.class);
                if (config != null && config.pools != null) {
                    pools = config.pools;
                    return;
                }
            }
        }

        pools = new ArrayList<>();
        for (int i = 0; i < DEFAULT_POOL_CHART_IDS.length; i++) {
            List<Integer> chartIds = new ArrayList<>();
            for (int id : DEFAULT_POOL_CHART_IDS[i]) {
                chartIds.add(id);
            }
            // 内置池均默认启用，玩家建房后至少有两个池可轮换。
            pools.add(new PoolDefinition(i, null, true, chartIds));
        }
        savePools();
    }

    private void loadCache() throws IOException {
        if (!Files.exists(cacheFile)) {
            return;
        }

        try (Reader reader = Files.newBufferedReader(cacheFile)) {
            Map<Integer, ChartInfo> cache = GsonUtil.getGson().fromJson(reader, CHART_CACHE_TYPE);
            if (cache != null) {
                chartInfos.putAll(cache);
            }
        }
    }

    private ChartInfo loadChartInfo(int chartId) throws IOException {
        ChartInfo info = chartInfos.get(chartId);
        if (info != null) {
            return info;
        }

        info = PhiraFetcher.GET_CHART_INFO.apply(chartId);
        chartInfos.put(chartId, info);
        return info;
    }

    private ChartInfo requireChartInfo(int chartId) {
        ChartInfo info = chartInfos.get(chartId);
        if (info == null) {
            throw new IllegalStateException("Chart info is not loaded: " + chartId);
        }
        return info;
    }

    private PoolDefinition requirePool(int poolId) {
        PoolDefinition pool = findPoolDefinition(poolId);
        if (pool == null) {
            throw new IllegalArgumentException("Pool not found: " + poolId);
        }
        return pool;
    }

    private PoolDefinition findPoolDefinition(int poolId) {
        return pools.stream()
                .filter(pool -> pool.id == poolId)
                .findFirst()
                .orElse(null);
    }

    private long countDefaultPools() {
        return pools.stream().filter(pool -> pool.defaultFlag).count();
    }

    private List<PoolDefinition> sortedPools() {
        return pools.stream()
                .sorted(Comparator.comparingInt((PoolDefinition pool) -> pool.order).thenComparingInt(pool -> pool.id))
                .toList();
    }

    private int nextOrder() {
        return pools.stream()
                .mapToInt(pool -> pool.order)
                .max()
                .orElse(0) + ORDER_STEP;
    }

    /**
     * Cuts every chart matching the rule into pools of at most {@code sizeLimit} charts.
     *
     * <p>Existing pools of the same category are left untouched, so regeneration is
     * additive and can be repeated safely. The whole batch is persisted once, because
     * a large catalogue easily produces hundreds of pools.
     *
     * @return ids of the pools that were created
     */
    public synchronized List<Integer> generatePoolsInternal(ScreeningRule rule, int sizeLimit, Integer roundsPerStay)
            throws IOException {
        if (sizeLimit < 1) {
            throw new IllegalArgumentException("Pool size limit must be positive");
        }
        List<ChartInfo> matched = ChartIndex.search(rule, Integer.MAX_VALUE);
        if (matched.isEmpty()) {
            return List.of();
        }

        List<Integer> created = new ArrayList<>();
        int nextId = pools.stream().mapToInt(pool -> pool.id).max().orElse(0) + 1;
        // Order advances monotonically, so it is computed once instead of rescanning every pool.
        int order = nextOrder();

        for (int start = 0; start < matched.size(); start += sizeLimit) {
            if (created.size() >= MAX_GENERATED_POOLS) {
                Server.getLogger().warn("Stopped at {} generated pools; {} charts were left over. "
                                + "Raise sizeLimit or generate in several passes.",
                        MAX_GENERATED_POOLS, matched.size() - start);
                break;
            }
            List<ChartInfo> slice = matched.subList(start, Math.min(start + sizeLimit, matched.size()));
            List<Integer> chartIds = slice.stream().map(ChartInfo::getId).toList();

            PoolDefinition pool = new PoolDefinition(nextId, null, false, chartIds);
            pool.category = rule.category();
            pool.sizeLimit = sizeLimit;
            pool.roundsPerStay = roundsPerStay;
            pool.order = order;
            order += ORDER_STEP;
            pools.add(pool);
            created.add(nextId++);

            // Reuse the already fetched metadata instead of hitting the network again.
            slice.forEach(chart -> chartInfos.putIfAbsent(chart.getId(), chart));
        }

        saveCache();
        savePools();
        Server.getLogger().info("Generated {} {} pools from {} charts (sizeLimit={})", created.size(),
                rule.category(), matched.size(), sizeLimit);
        return created;
    }

    /**
     * Creates several empty pools at once, so an operator can stage a batch and then fill
     * each one by hand. Ids are assigned server side to avoid races between clients.
     *
     * @return ids of the pools that were created
     */
    public synchronized List<Integer> createEmptyPoolsInternal(int count, PoolCategory category,
                                                             Integer sizeLimit, Integer roundsPerStay) {
        if (count < 1 || count > MAX_BATCH_POOLS) {
            throw new IllegalArgumentException("Pool count must be between 1 and " + MAX_BATCH_POOLS);
        }
        List<Integer> created = new ArrayList<>();
        int nextId = pools.stream().mapToInt(pool -> pool.id).max().orElse(0) + 1;
        int order = nextOrder();

        for (int index = 0; index < count; index++) {
            PoolDefinition pool = new PoolDefinition(nextId, null, false, List.of());
            pool.category = category == null ? PoolCategory.MANUAL : category;
            pool.sizeLimit = sizeLimit;
            pool.roundsPerStay = roundsPerStay;
            pool.order = order;
            order += ORDER_STEP;
            pools.add(pool);
            created.add(nextId++);
        }

        savePoolsUnchecked();
        Server.getLogger().info("Created {} empty {} pools: {}", created.size(), category, created);
        return created;
    }

    /** @return ids of pools already generated for the category */
    public synchronized List<Integer> poolIdsByCategoryInternal(PoolCategory category) {
        return sortedPools().stream()
                .filter(pool -> pool.category == category)
                .map(pool -> pool.id)
                .toList();
    }

    public record TransferResult(int imported, String backupFile) {
    }

    /**
     * Strictly validates and commits pool definitions under the pool owner lock. Import never
     * fetches chart metadata: validation and persistence are entirely local and offline.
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
        List<PoolDefinition> incoming = parsePools(document);
        savePools(); // Pool mutations save eagerly; flush once more before taking the backup.
        String backupFile;
        try {
            backupFile = backup.call();
        } catch (Exception e) {
            throw new IOException("Failed to back up chart pools before import", e);
        }
        Map<Integer, PoolDefinition> updated = new LinkedHashMap<>();
        if (merge) {
            for (PoolDefinition pool : pools) {
                updated.put(pool.id, pool);
            }
        }
        for (PoolDefinition pool : incoming) {
            updated.put(pool.id, pool); // Incoming definitions replace current definitions with the same id.
        }
        List<PoolDefinition> committed = new ArrayList<>(updated.values());
        PoolConfig config = new PoolConfig();
        config.pools = committed;
        writeAtomically(poolFile, config);
        pools = committed;
        return new TransferResult(committed.size(), backupFile == null ? "" : backupFile);
    }

    private static List<PoolDefinition> parsePools(String document) {
        JsonObject object = requireObject(parseDocument(document), "谱池数据必须是对象");
        requireOnlyFields(object, "pools");
        JsonArray array = requireArray(requireField(object, "pools"), "pools");
        List<PoolDefinition> parsed = new ArrayList<>();
        Set<Integer> ids = new java.util.HashSet<>();
        for (JsonElement element : array) {
            PoolDefinition pool = parsePool(element);
            if (!ids.add(pool.id)) {
                throw new IllegalArgumentException("谱池 ID 重复: " + pool.id);
            }
            parsed.add(pool);
        }
        return parsed;
    }

    private static PoolDefinition parsePool(JsonElement element) {
        JsonObject object = requireObject(element, "谱池必须是对象");
        requireOnlyFields(object, "id", "favorite_id", "default", "chart_ids", "category",
                "size_limit", "rounds_per_stay", "order", "submission_open");
        // Pool ids are unique integers; the built-in legacy pools start at zero.
        int id = requireInt(requireField(object, "id"), "id");
        Integer favoriteId = nullableInt(object, "favorite_id");
        boolean defaultFlag = object.has("default") && requireBoolean(object.get("default"), "default");
        List<Integer> chartIds = new ArrayList<>();
        if (object.has("chart_ids") && !object.get("chart_ids").isJsonNull()) {
            JsonArray charts = requireArray(object.get("chart_ids"), "chart_ids");
            for (JsonElement chart : charts) {
                chartIds.add(requirePositiveInt(chart, "chart_ids"));
            }
        }
        PoolCategory category = PoolCategory.MANUAL;
        if (object.has("category") && !object.get("category").isJsonNull()) {
            String value = requireString(object.get("category"), "category");
            try {
                category = PoolCategory.valueOf(value);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("非法谱池分类: " + value, e);
            }
        }
        Integer sizeLimit = nullableInt(object, "size_limit");
        Integer roundsPerStay = nullableInt(object, "rounds_per_stay");
        int order = object.has("order") ? requireInt(object.get("order"), "order") : 0;
        boolean submissionOpen = object.has("submission_open")
                && requireBoolean(object.get("submission_open"), "submission_open");

        PoolDefinition pool = new PoolDefinition(id, favoriteId, defaultFlag, distinct(chartIds));
        pool.category = category;
        pool.sizeLimit = sizeLimit;
        pool.roundsPerStay = roundsPerStay;
        pool.order = order;
        pool.submissionOpen = submissionOpen;
        return pool;
    }

    private static Integer nullableInt(JsonObject object, String field) {
        return object.has(field) && !object.get(field).isJsonNull()
                ? requireInt(object.get(field), field) : null;
    }

    /** Drop unusable entries and backfill defaults. Gson bypasses field initializers, so absent keys land as null. */
    private void normalizePools() {
        if (pools == null) {
            pools = new ArrayList<>();
            return;
        }
        pools = new ArrayList<>(pools);
        pools.removeIf(Objects::isNull);
        for (PoolDefinition pool : pools) {
            if (pool.chartIds == null) {
                pool.chartIds = new ArrayList<>();
            }
            if (pool.category == null) {
                pool.category = PoolCategory.MANUAL;
            }
            pool.chartIds = distinct(pool.chartIds);
        }
        ensureDefaultRotation();
    }

    /** 旧配置只启用一个默认池时自动补入第一个可用池，避免玩家房间永远单池自转。 */
    private void ensureDefaultRotation() {
        long nonEmpty = pools.stream().filter(pool -> !pool.chartIds.isEmpty()).count();
        if (countDefaultPools() != 1 || nonEmpty < 2) {
            return;
        }
        pools.stream()
                .filter(pool -> !pool.defaultFlag && !pool.chartIds.isEmpty())
                .min(Comparator.comparingInt((PoolDefinition pool) -> pool.order).thenComparingInt(pool -> pool.id))
                .ifPresent(pool -> {
                    pool.defaultFlag = true;
                    Server.getLogger().info("Enabled pool {} by default so new player rooms can rotate", pool.id);
                });
    }

    private void validatePools() {
        if (pools.isEmpty()) {
            throw new IllegalStateException("No chart pools configured");
        }

        for (PoolDefinition pool : pools) {
            if (pool.chartIds.isEmpty()) {
                Server.getLogger().warn("Pool {} is empty, rooms will skip it", pool.id);
            }
        }
    }

    private static PoolSnapshot snapshotOf(PoolDefinition pool) {
        return new PoolSnapshot(pool.id, pool.favoriteId, pool.defaultFlag, List.copyOf(pool.chartIds),
                pool.category, pool.sizeLimit, pool.roundsPerStay, pool.order, pool.submissionOpen);
    }

    /** Whether players may submit charts into this pool. */
    public synchronized boolean isSubmissionOpenInternal(int poolId) {
        return requirePool(poolId).submissionOpen;
    }

    /** Pool ids that currently accept submissions, used by the player facing listing. */
    public synchronized List<PoolSnapshot> listOpenForSubmissionInternal() {
        return sortedPools().stream()
                .filter(pool -> pool.submissionOpen)
                .map(ChartPool::snapshotOf)
                .toList();
    }

    private static List<Integer> distinct(List<Integer> chartIds) {
        if (chartIds == null || chartIds.isEmpty()) {
            return new ArrayList<>();
        }
        return chartIds.stream()
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private List<Integer> getAllChartIds() {
        return pools.stream()
                .flatMap(pool -> pool.chartIds.stream())
                .distinct()
                .toList();
    }

    private void savePools() throws IOException {
        PoolConfig config = new PoolConfig();
        config.pools = pools;
        writeAtomically(poolFile, config);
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

    private static int requirePositiveInt(JsonElement element, String field) {
        int value = requireInt(element, field);
        if (value <= 0) {
            throw new IllegalArgumentException(field + " 必须是正整数");
        }
        return value;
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

    private void savePoolsUnchecked() {
        try {
            savePools();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to save chart pools", e);
        }
    }

    private void saveCache() throws IOException {
        Files.createDirectories(cacheFile.getParent());
        Map<Integer, ChartInfo> sortedCache = chartInfos.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue, (a, b) -> a, LinkedHashMap::new));
        try (Writer writer = Files.newBufferedWriter(cacheFile)) {
            GsonUtil.getGson().toJson(sortedCache, writer);
        }
    }

    /**
     * Immutable view of a pool definition.
     *
     * @param roundsPerStay rounds to play before rotating, {@code null} to use the room-level interval
     * @param sizeLimit     intended pool size, {@code null} when unbounded
     */
    public record PoolSnapshot(int id, Integer favoriteId, boolean defaultFlag, List<Integer> chartIds,
                               PoolCategory category, Integer sizeLimit, Integer roundsPerStay, int order,
                               boolean submissionOpen) {
    }

    private static final class PoolConfig {
        private List<PoolDefinition> pools = new ArrayList<>();
    }

    private static final class PoolDefinition {
        private int id;
        private Integer favoriteId;
        private boolean defaultFlag;
        private List<Integer> chartIds = new ArrayList<>();
        private PoolCategory category = PoolCategory.MANUAL;
        private Integer sizeLimit;
        private Integer roundsPerStay;
        private int order;
        /** Whether players may submit charts into this pool. */
        private boolean submissionOpen;

        private PoolDefinition(int id, Integer favoriteId, boolean defaultFlag, List<Integer> chartIds) {
            this.id = id;
            this.favoriteId = favoriteId;
            this.defaultFlag = defaultFlag;
            this.chartIds = new ArrayList<>(chartIds);
        }
    }
}
