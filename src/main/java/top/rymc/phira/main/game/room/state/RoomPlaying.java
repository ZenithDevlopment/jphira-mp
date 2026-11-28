package top.rymc.phira.main.game.room.state;

import top.rymc.phira.main.Server;
import top.rymc.phira.main.data.ChartInfo;
import top.rymc.phira.main.data.GameRecord;
import top.rymc.phira.main.data.RoundRecord;
import top.rymc.phira.main.game.exception.GameOperationException;
import top.rymc.phira.main.game.player.Player;
import top.rymc.phira.main.game.player.operations.PlayerOperations;
import top.rymc.phira.main.game.point.PlayerPointService;
import top.rymc.phira.main.game.record.PhiraRecord;
import top.rymc.phira.main.game.record.RoundRecordService;
import top.rymc.phira.main.game.room.local.LocalRoom;
import top.rymc.phira.main.util.ExecutorServiceManager;
import top.rymc.phira.main.util.PhiraFetcher;
import top.rymc.phira.main.util.ThreadFactoryCompat;
import top.rymc.phira.protocol.data.monitor.judge.JudgeEvent;
import top.rymc.phira.protocol.data.monitor.touch.TouchFrame;
import top.rymc.phira.protocol.data.state.GameState;
import top.rymc.phira.protocol.data.state.Playing;
import top.rymc.phira.protocol.data.state.SelectChart;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public final class RoomPlaying extends RoomGameState {

    private static final int FORCE_FINISH_NOTICE_SECONDS = 10;
    private static final long RECORD_CLOCK_SKEW_MILLIS = 60_000;
    private static final ExecutorService RECOVERY_EXECUTOR = Executors.newFixedThreadPool(
            2,
            ThreadFactoryCompat.THREAD_FACTORY_CREATOR.apply("Round-Record-Recovery")
    );
    private static final Set<Future<?>> PENDING_SETTLEMENTS = ConcurrentHashMap.newKeySet();

    static {
        ExecutorServiceManager.registerService(RECOVERY_EXECUTOR);
    }

    private enum FinishReason {
        NORMAL,
        TIMEOUT,
        ADMIN
    }

    /**
     * Lower bound for the forced end, whatever the room is configured to.
     *
     * <p>Most charts have no probed duration (probing costs two range requests per chart and the
     * upstream rate limits bursts, so only a few dozen of the catalogue are known), so this floor
     * is what actually applies to most rounds. One hour covers the longest realistic chart plus
     * loading and submission; a shorter ceiling silently truncates real play and voids scores.
     */
    private static final int MIN_FORCE_FINISH_SECONDS = 3600;

    /** Extra time on top of the chart length for loading and submitting the score. */
    private static final int FORCE_FINISH_GRACE_SECONDS = 120;

    /**
     * Everything here is keyed by player id, never by {@link Player}.
     *
     * <p>A reconnect swaps the player instance, so object keys would silently split one player
     * into two: duplicated ranking rows, a lost readiness, and truncated replay data.
     */
    private final Set<Integer> activePlayerIds = ConcurrentHashMap.newKeySet();
    private final Set<Integer> donePlayerIds = ConcurrentHashMap.newKeySet();
    private final Set<Integer> submittingPlayerIds = ConcurrentHashMap.newKeySet();

    private final Map<Integer, GameRecord> gameRecords = new ConcurrentHashMap<>();
    private final Map<Integer, String> playerNames = new ConcurrentHashMap<>();
    private final Map<Integer, PhiraRecord> playerRecords = new ConcurrentHashMap<>();

    private final Map<Integer, List<TouchFrame>> touchFrames = new ConcurrentHashMap<>();
    private final Map<Integer, List<JudgeEvent>> judgeEvents = new ConcurrentHashMap<>();
    private final Set<ScheduledFuture<?>> forceFinishTasks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean roundFinished = new AtomicBoolean(false);
    private final AtomicBoolean acceptingResults = new AtomicBoolean(true);
    private final AtomicBoolean forceFinishCountdownStarted = new AtomicBoolean(false);
    private volatile String roundId;
    private volatile long resultsClosedAt;
    /** When the round went live; stamped into the round record. */
    private final long startedAt = System.currentTimeMillis();

    public RoomPlaying(LocalRoom room, Consumer<RoomGameState> stateUpdater) {
        super(room, stateUpdater);
    }

    public RoomPlaying(LocalRoom room, Consumer<RoomGameState> stateUpdater, ChartInfo chart) {
        super(room, stateUpdater, chart);
    }

    public RoomPlaying(LocalRoom room, Consumer<RoomGameState> stateUpdater, ChartInfo chart,
                       Set<Integer> activePlayerIds) {
        super(room, stateUpdater, chart);
        this.activePlayerIds.addAll(activePlayerIds);
        // Registered here rather than on the first submitted record: if every player stalls on
        // the loading screen without submitting or disconnecting, the round would never end.
        startForceFinishCountdown();
    }

    @Override
    public void handleJoin(Player player) {
        player.operations().ifPresent(op -> op.receiveChat(SYSTEM_PLAYER_ID, "房间当前正在游戏中，请静待游戏结束"));
    }

    @Override
    public void handleLeave(Player player) {
        if (acceptingResults.get() && activePlayerIds.contains(player.getId())) {
            finishPlayer(player, false);
        }
    }

    @Override
    public void requireStart(Player player) {
        throw GameOperationException.permissionDenied();
    }

    @Override
    public void ready(Player player) {
        throw GameOperationException.invalidState();
    }

    @Override
    public void cancelReady(Player player) {
        throw GameOperationException.invalidState();
    }

    @Override
    public void touchSend(Player player, List<TouchFrame> touchFrames) {
        if (acceptingResults.get() && activePlayerIds.contains(player.getId()) && !donePlayerIds.contains(player.getId())) {
            this.touchFrames.computeIfAbsent(player.getId(), p -> new CopyOnWriteArrayList<>()).addAll(touchFrames);
        }
    }

    @Override
    public void judgeSend(Player player, List<JudgeEvent> judgeEvents) {
        if (acceptingResults.get() && activePlayerIds.contains(player.getId()) && !donePlayerIds.contains(player.getId())) {
            this.judgeEvents.computeIfAbsent(player.getId(), p -> new CopyOnWriteArrayList<>()).addAll(judgeEvents);
        }
    }

    @Override
    public void abort(Player player) {
        int id = player.getId();
        if (!acceptingResults.get() || !activePlayerIds.contains(id) || donePlayerIds.contains(id)) {
            return;
        }

        try {
            broadcast(op -> op.gameAbort(id));
        } finally {
            finishPlayer(player, true);
        }
    }

    @Override
    public void played(Player player, int recordId) {
        if (!room.callStateTask(() -> beginSubmission(player))) {
            return;
        }

        GameRecord record;
        try {
            record = PhiraFetcher.GET_RECORD_INFO.toIntFunction(e -> {
                throw GameOperationException.recordNotFound();
            }).apply(recordId);
        } catch (RuntimeException e) {
            room.callStateTask(() -> {
                failSubmission(player);
                return null;
            });
            throw GameOperationException.recordSubmitFailed();
        }

        room.callStateTask(() -> {
            acceptRecord(player, record);
            return null;
        });
    }

    private boolean beginSubmission(Player player) {
        int id = player.getId();
        if (!acceptingResults.get() || !activePlayerIds.contains(id)
                || donePlayerIds.contains(id) || !submittingPlayerIds.add(id)) {
            return false;
        }
        return true;
    }

    private void failSubmission(Player player) {
        int id = player.getId();
        submittingPlayerIds.remove(id);
        if (!acceptingResults.get() || !activePlayerIds.contains(id) || donePlayerIds.contains(id)) {
            return;
        }
        player.operations().ifPresent(op -> op.receiveChat(SYSTEM_PLAYER_ID, "网络错误导致成绩提交失败，本轮将视为放弃。"));
        broadcastSystemMessage("因网络错误导致 " + player.getName() + " 成绩提交失败，已视为放弃本轮。");
        broadcast(op -> op.gameAbort(player.getId()));
        finishPlayer(player, true);
    }

    private void acceptRecord(Player player, GameRecord record) {
        int id = player.getId();
        submittingPlayerIds.remove(id);
        if (!acceptingResults.get() || !activePlayerIds.contains(id) || donePlayerIds.contains(id)) {
            return;
        }
        if (!isValidRecord(record, id, System.currentTimeMillis() + RECORD_CLOCK_SKEW_MILLIS)) {
            Server.getLogger().warn("Rejected record in room {}: owner={}, chart={}, time={}",
                    room.getRoomId(), record == null ? null : record.getPlayer(),
                    record == null ? null : record.getChart(), record == null ? null : record.getTime());
            throw GameOperationException.recordMismatch();
        }
        if (PlayerPointService.isRecordSettled(record.getId())) {
            throw GameOperationException.recordAlreadySettled();
        }

        try {
            playerNames.putIfAbsent(id, player.getName());
            gameRecords.put(id, record);
            savePhiraRecord(player, record);
            Server.getLogger().info("Round in {}: {} submitted record {} (score {})",
                    room.getRoomId(), player.getName(), record.getId(), record.getScore());

            String message = String.format(
                    """
                    [%s] %s 的分数: %s, 准度: %s%%, 误差: ±%sms, 无暇度分数: %s
                        Perfect: %s, Good: %s, Bad: %s, Miss: %s
                    """,
                    id,
                    player.getName(),
                    record.getScore(),
                    record.getAccuracy() * 100,
                    record.getStd() * 1000,
                    record.getStdScore(),
                    record.getPerfect(),
                    record.getGood(),
                    record.getBad(),
                    record.getMiss()
            );

            broadcastSystemMessage(message);
            startForceFinishCountdown();
        } finally {
            finishPlayer(player, true);
        }
    }

    private boolean isValidRecord(GameRecord record, int playerId) {
        return isValidRecord(record, playerId, 0);
    }

    private boolean isValidRecord(GameRecord record, int playerId, long notAfter) {
        if (record == null || record.getPlayer() != playerId || record.getChart() != chart.getId()
                || record.getTime() == null) {
            return false;
        }
        long recordTime = record.getTime().toInstant().toEpochMilli();
        return recordTime >= startedAt && (notAfter <= 0 || recordTime <= notAfter);
    }

    private void savePhiraRecord(Player player, GameRecord record) {
        int id = player.getId();
        List<TouchFrame> playerTouchFrames = touchFrames.getOrDefault(id, List.of());
        List<JudgeEvent> playerJudgeEvents = judgeEvents.getOrDefault(id, List.of());

        if (playerTouchFrames.isEmpty() && playerJudgeEvents.isEmpty()) {
            return;
        }

        PhiraRecord phiraRecord = new PhiraRecord(
                record.getId(),
                record.getTime().toInstant().toEpochMilli(),
                chart.getId(),
                chart.getName(),
                id,
                player.getName(),
                playerTouchFrames,
                playerJudgeEvents
        );

        playerRecords.put(id, phiraRecord);
    }

    private void startForceFinishCountdown() {
        // Compare-and-set: two players submitting at once must not schedule the task twice.
        if (!forceFinishCountdownStarted.compareAndSet(false, true)) {
            return;
        }

        int forceFinishSeconds = effectiveForceFinishSeconds();
        Server.getLogger().info(
                "Room {} round on '{}' ({}s chart) will force finish after {}s (configured {})",
                room.getRoomId(), chart.getName(), chart.getDurationSeconds(), forceFinishSeconds,
                room.getSetting().getForceFinishSeconds());
        if (forceFinishSeconds > FORCE_FINISH_NOTICE_SECONDS) {
            forceFinishTasks.add(TIMER.schedule(
                    () -> room.runStateTask(() -> broadcastSystemMessage("本轮游戏将在 " + FORCE_FINISH_NOTICE_SECONDS + " 秒后强制结束。")),
                    forceFinishSeconds - FORCE_FINISH_NOTICE_SECONDS,
                    TimeUnit.SECONDS
            ));
        }
        forceFinishTasks.add(TIMER.schedule(
                () -> room.runStateTask(this::forceFinishGame),
                forceFinishSeconds,
                TimeUnit.SECONDS
        ));
    }

    /**
     * How long the round may run before it is ended regardless of progress.
     *
     * <p>The configured value is a floor for the stuck-player fallback, never a cap on song
     * length: ending a 3 minute chart on a 120 second timer cuts it off mid-play and voids
     * everyone's score. The chart's own length wins when it is longer, plus a grace window that
     * covers loading and submitting afterwards.
     */
    public int effectiveForceFinishSeconds() {
        int configured = room.getSetting().getForceFinishSeconds();
        int floor = configured <= 0 ? MIN_FORCE_FINISH_SECONDS : Math.max(configured, MIN_FORCE_FINISH_SECONDS);

        Integer duration = chart.getDurationSeconds();
        if (duration == null || duration <= 0) {
            return floor;
        }
        return Math.max(floor, duration + FORCE_FINISH_GRACE_SECONDS);
    }

    public void forceFinishByServer() {
        room.runStateTask(() -> finishRound(FinishReason.ADMIN));
    }

    @Override
    public void dispose() {
        forceFinishTasks.forEach(task -> task.cancel(false));
        forceFinishTasks.clear();
    }

    private void forceFinishGame() {
        finishRound(FinishReason.TIMEOUT);
    }

    private void cancelForceFinishCountdown() {
        forceFinishTasks.forEach(task -> task.cancel(false));
        forceFinishTasks.clear();
    }

    private void finishPlayer(Player player, boolean updateClientState) {
        donePlayerIds.add(player.getId());

        if (updateClientState && player.isOnline()) {
            player.operations().ifPresent(op -> {
                op.updateHostStatus(true);
                op.enterState(new SelectChart(chart.getId()));
            });
        }

        if (isAllOnlineActivePlayersDone()) {
            finishRound(FinishReason.NORMAL);
        }
    }

    private void finishRound(FinishReason reason) {
        if (!roundFinished.compareAndSet(false, true)) {
            return;
        }

        acceptingResults.set(false);
        resultsClosedAt = System.currentTimeMillis();
        roundId = RoundRecordService.nextId(room.getRoomId(), resultsClosedAt);
        room.getChartPool().finishPlayingRound(room.getSetting().getRefreshIntervalRounds());
        cancelForceFinishCountdown();

        if (reason == FinishReason.ADMIN) {
            abortIncompletePlayers();
            transitionToSelectChart();
            scheduleSettlement(() -> {
                try {
                    settleAndArchive(List.of(), true, Map.of(), System.currentTimeMillis());
                } catch (Exception e) {
                    Server.getLogger().error("Failed to archive aborted round {} in room {}; closing will continue",
                            roundId, room.getRoomId(), e);
                }
            });
            Server.getLogger().info("Round in {} was force ended and scheduled as aborted", room.getRoomId());
            return;
        }

        Map<Integer, GameRecord> records = new LinkedHashMap<>(gameRecords);
        Map<Integer, String> names = new LinkedHashMap<>(playerNames);
        transitionToSelectChart();

        scheduleSettlement(() -> {
            try {
                recoverMissingRecords(records, names);
            } catch (Exception e) {
                Server.getLogger().warn("Could not recover missing records in room {}: {}", room.getRoomId(), e.getMessage());
            }
            settleSnapshot(records, names, reason);
        });
    }

    private void scheduleSettlement(Runnable task) {
        CompletableFuture<Void> settlement = CompletableFuture.runAsync(task, RECOVERY_EXECUTOR);
        PENDING_SETTLEMENTS.add(settlement);
        settlement.whenComplete((ignored, error) -> PENDING_SETTLEMENTS.remove(settlement));
    }

    private void abortIncompletePlayers() {
        for (int playerId : activePlayerIds) {
            if (donePlayerIds.contains(playerId)) {
                continue;
            }
            room.getPlayerManager().getPlayers().stream()
                    .filter(player -> player.getId() == playerId && player.isOnline())
                    .forEach(player -> player.operations().ifPresent(op -> {
                        op.gameAbort(playerId);
                        op.enterState(new SelectChart(chart.getId()));
                    }));
            donePlayerIds.add(playerId);
        }
    }

    private void transitionToSelectChart() {
        RoomSelectChart state = new RoomSelectChart(room, stateUpdater);
        for (Player player : room.getPlayerManager().getPlayers()) {
            if (player.isOnline()) {
                player.operations().ifPresent(op -> op.updateHostStatus(true));
            }
        }
        broadcast(PlayerOperations::gameEnd);
        updateGameState(state);
        state.broadcastVoteBoardHint();
        state.activate();
    }

    private void settleSnapshot(Map<Integer, GameRecord> records, Map<Integer, String> names, FinishReason reason) {
        Server.getLogger().info("Round in {} ended: {} of {} player(s) submitted a record ({})",
                room.getRoomId(), records.size(), activePlayerIds.size(), reason);
        try {
            RankingPresentation presentation = settleRanking(records, names);
            if (presentation != null) {
                room.runStateTask(() -> presentRanking(presentation));
            }
        } catch (Exception e) {
            Server.getLogger().error("Failed to settle round {} in room {}; it remains in the recovery ledger",
                    roundId, room.getRoomId(), e);
        }
    }

    public static void awaitPendingSettlements(long timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        for (Future<?> settlement : List.copyOf(PENDING_SETTLEMENTS)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                settlement.get(remaining, TimeUnit.NANOSECONDS);
            } catch (Exception e) {
                return;
            }
        }
    }

    public static void shutdownRecoveryExecutor() {
        RECOVERY_EXECUTOR.shutdownNow();
        try {
            RECOVERY_EXECUTOR.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Pulls scores from Phira for players whose submission packet never arrived.
     *
     * <p>The client syncs its result to Phira on its own, so a round that ended without a
     * {@code played} packet still leaves a trace there. Only records for this exact chart that
     * were created after this round started are accepted, so an earlier play of the same chart
     * cannot be mistaken for this one.
     */
    private void recoverMissingRecords(Map<Integer, GameRecord> records, Map<Integer, String> names) {
        for (int playerId : activePlayerIds) {
            if (records.containsKey(playerId)) {
                continue;
            }
            try {
                for (GameRecord candidate : PhiraFetcher.GET_RECENT_RECORDS.apply(playerId)) {
                    if (!isValidRecord(candidate, playerId, resultsClosedAt)) {
                        continue;
                    }
                    records.put(playerId, candidate);
                    String name = room.getPlayerManager().getPlayers().stream()
                            .filter(player -> player.getId() == playerId)
                            .map(Player::getName)
                            .findFirst()
                            .orElse("#" + playerId);
                    names.putIfAbsent(playerId, name);
                    Server.getLogger().info("Recovered record {} for {} (score {}) from Phira",
                            candidate.getId(), name, candidate.getScore());
                    break;
                }
            } catch (Exception e) {
                Server.getLogger().warn("Could not recover record for player {}: {}", playerId, e.getMessage());
            }
        }
    }

    private RankingPresentation settleRanking(Map<Integer, GameRecord> records, Map<Integer, String> names) {
        long finishedAt = System.currentTimeMillis();
        if (records.isEmpty()) {
            settleAndArchive(List.of(), false, Map.of(), finishedAt);
            return null;
        }

        List<Map.Entry<Integer, GameRecord>> ranking = records.entrySet().stream()
                .sorted(Map.Entry.<Integer, GameRecord>comparingByValue(
                                Comparator.comparingInt(GameRecord::getScore).reversed()
                                        .thenComparing(Comparator.comparingDouble(GameRecord::getAccuracy).reversed())
                                        .thenComparingDouble(GameRecord::getStd))
                        .thenComparingInt(Map.Entry::getKey)
                )
                .toList();

        boolean awardPoints = records.size() >= 2 || activePlayerIds.size() == 1;
        List<RankedPlayer> ranked = new ArrayList<>(ranking.size());
        Map<Integer, PlayerPointService.RoundStats> stats = new LinkedHashMap<>();
        int rank = 0;
        GameRecord previous = null;
        for (int i = 0; i < ranking.size(); i++) {
            Map.Entry<Integer, GameRecord> entry = ranking.get(i);
            GameRecord record = entry.getValue();
            if (previous == null || compareRecord(record, previous) != 0) {
                rank = i + 1;
            }
            ranked.add(new RankedPlayer(entry.getKey(), nameOf(names, entry.getKey()), record, rank,
                    awardPoints ? getPointsByRank(rank) : 0));
            stats.put(entry.getKey(), new PlayerPointService.RoundStats(
                    true, awardPoints && rank == 1, finishedAt, record.getId()));
            previous = record;
        }

        List<RoundRecord.PlayerResult> draftResults = ranked.stream()
                .map(entry -> new RoundRecord.PlayerResult(
                        entry.playerId(),
                        entry.name(),
                        entry.rank(),
                        entry.record().getScore(),
                        entry.record().getAccuracy(),
                        entry.record().getStd(),
                        entry.gainedPoints(),
                        0
                ))
                .toList();
        PlayerPointService.SettlementResult settlement = settleAndArchive(draftResults, false, stats, finishedAt);
        Map<Integer, Integer> totals = settlement.totals();

        return new RankingPresentation(List.copyOf(ranked), totals);
    }

    private void presentRanking(RankingPresentation presentation) {
        if (room.isClosing()) {
            return;
        }
        broadcastSystemMessage(MESSAGE_SEPARATOR);
        broadcastSystemMessage("本轮排名");
        for (RankedPlayer entry : presentation.ranked()) {
            int totalPoints = presentation.totals().getOrDefault(entry.playerId(), 0);
            broadcastSystemMessage(String.format(
                    "%d. %s - 分数: %s, 准度: %s%%, 误差: ±%sms, 积分: +%s, 总积分: %s",
                    entry.rank(),
                    entry.name(),
                    entry.record().getScore(),
                    entry.record().getAccuracy() * 100,
                    entry.record().getStd() * 1000,
                    entry.gainedPoints(),
                    totalPoints
            ));
        }
        broadcastSystemMessage(MESSAGE_SEPARATOR);
    }

    private PlayerPointService.SettlementResult settleAndArchive(List<RoundRecord.PlayerResult> results,
                                                                  boolean aborted,
                                                                  Map<Integer, PlayerPointService.RoundStats> stats,
                                                                  long finishedAt) {
        RoundRecord draft = new RoundRecord(
                roundId,
                room.getRoomId(),
                chart.getId(),
                chart.getName(),
                startedAt,
                finishedAt,
                List.copyOf(results),
                aborted
        );
        PlayerPointService.SettlementResult settlement = PlayerPointService.settleRound(roundId, draft, stats);
        if (settlement.needsArchive()) {
            PlayerPointService.archiveRound(roundId);
        }
        return settlement;
    }

    /** Falls back to the id when the player already left, so the ranking row is never blank. */
    private String nameOf(Map<Integer, String> names, int playerId) {
        String name = names.get(playerId);
        if (name != null) {
            return name;
        }
        return room.getPlayerManager().getPlayers().stream()
                .filter(player -> player.getId() == playerId)
                .map(Player::getName)
                .findFirst()
                .orElse("#" + playerId);
    }

    private record RankedPlayer(int playerId, String name, GameRecord record, int rank, int gainedPoints) {
    }

    private record RankingPresentation(List<RankedPlayer> ranked, Map<Integer, Integer> totals) {
    }

    private int compareRecord(GameRecord a, GameRecord b) {
        return Comparator.comparingInt(GameRecord::getScore).reversed()
                .thenComparing(Comparator.comparingDouble(GameRecord::getAccuracy).reversed())
                .thenComparingDouble(GameRecord::getStd)
                .compare(a, b);
    }

    private int getPointsByRank(int rank) {
        return switch (rank) {
            case 1 -> 100;
            case 2 -> 75;
            case 3 -> 50;
            case 4 -> 25;
            default -> 10;
        };
    }

    private boolean isAllOnlineActivePlayersDone() {
        // Looked up per id so a player who reconnected mid round still counts as active.
        Set<Integer> onlineActive = activePlayerIds.stream()
                .filter(id -> room.getPlayerManager().getPlayers().stream()
                        .anyMatch(player -> player.getId() == id && player.isOnline()))
                .collect(Collectors.toSet());

        return donePlayerIds.containsAll(onlineActive);
    }

    @Override
    public GameState toProtocol() {
        return new Playing();
    }
}
