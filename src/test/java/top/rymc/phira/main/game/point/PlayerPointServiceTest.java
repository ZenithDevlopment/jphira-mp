package top.rymc.phira.main.game.point;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.rymc.phira.main.data.RoundRecord;
import top.rymc.phira.main.game.player.Player;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlayerPointServiceTest {

    @TempDir
    Path directory;

    @Test
    void loadsLegacyPointMapAndDefaultsNewStatisticsToZero() throws Exception {
        Path file = directory.resolve("player-points.json");
        Files.writeString(file, "{\"7\":{\"name\":\"旧玩家\",\"points\":42}}");

        PlayerPointService service = new PlayerPointService(file);

        assertThat(service.summary(7)).isEqualTo(new PlayerPointService.PointSummary(42, 1, 0, 0, 0));
        assertThat(service.rankingPageInternal(10, 0)).isEqualTo(
                new PlayerPointService.RankingPage(List.of(
                        new PlayerPointService.RankEntry(7, "旧玩家", 42, 1, 0, 0, 0)), 1));

        service.addPointsBatchInternal(Map.of(7, 8), Map.of(7, "旧玩家"));
        assertThat(service.flushInternal()).isTrue();
        JsonObject saved = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertThat(saved.has("players")).isTrue();
        assertThat(saved.has("settled_rounds")).isTrue();
        assertThat(saved.getAsJsonObject("players").getAsJsonObject("7").get("points").getAsInt())
                .isEqualTo(50);
    }

    @Test
    void concurrentBatchAwardsDoNotLoseUpdates() throws Exception {
        PlayerPointService service = new PlayerPointService(directory.resolve("points.json"));
        int workers = 8;
        int awardsPerWorker = 500;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < workers; i++) {
                tasks.add(() -> {
                    int total = 0;
                    for (int award = 0; award < awardsPerWorker; award++) {
                        total = service.addPointsBatchInternal(
                                Map.of(1, 1), Map.of(1, "并发玩家")).get(1);
                    }
                    return total;
                });
            }
            List<Future<Integer>> futures = executor.invokeAll(tasks, 10, java.util.concurrent.TimeUnit.SECONDS);
            for (Future<Integer> future : futures) {
                future.get();
            }
            // Repeat the same batch concurrently to exercise replacement of an existing row.
            for (int i = 0; i < workers; i++) {
                tasks.add(() -> {
                    int total = 0;
                    for (int award = 0; award < awardsPerWorker; award++) {
                        total = service.addPointsBatchInternal(
                                Map.of(1, 1), Map.of(1, "并发玩家")).get(1);
                    }
                    return total;
                });
            }
            for (Future<Integer> future : executor.invokeAll(tasks.subList(workers, tasks.size()))) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(service.summary(1).points()).isEqualTo(workers * awardsPerWorker * 2);
    }

    @Test
    void concurrentSettlementsForSamePlayerDoNotLoseUpdates() throws Exception {
        PlayerPointService service = new PlayerPointService(directory.resolve("points.json"));
        int workers = 4;
        int roundsPerWorker = 5;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            List<Callable<PlayerPointService.SettlementResult>> tasks = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
                int workerId = worker;
                tasks.add(() -> {
                    PlayerPointService.SettlementResult last = null;
                    for (int round = 0; round < roundsPerWorker; round++) {
                        last = service.settleInternal("round-" + workerId + "-" + round,
                                Map.of(1, 1), Map.of(1, "玩家"),
                                Map.of(1, new PlayerPointService.RoundStats(true, false, 100)), null);
                    }
                    return last;
                });
            }
            for (Future<PlayerPointService.SettlementResult> future : executor.invokeAll(tasks)) {
                assertThat(future.get().duplicate()).isFalse();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(service.summary(1).points()).isEqualTo(workers * roundsPerWorker);
        assertThat(service.summary(1).validRounds()).isEqualTo(workers * roundsPerWorker);
    }

    @Test
    void usesCompetitionRanksAndReturnsPageTotal() {
        PlayerPointService service = new PlayerPointService(directory.resolve("points.json"));
        service.addPointsBatchInternal(Map.of(1, 100, 2, 100, 3, 80, 4, 0),
                Map.of(1, "甲", 2, "乙", 3, "丙", 4, "零分"));

        PlayerPointService.RankingPage first = service.rankingPageInternal(2, 0);
        assertThat(first.total()).isEqualTo(3);
        assertThat(first.entries()).extracting(PlayerPointService.RankEntry::playerId)
                .containsExactly(1, 2);
        assertThat(first.entries()).extracting(PlayerPointService.RankEntry::rank)
                .containsExactly(1, 1);

        PlayerPointService.RankingPage second = service.rankingPageInternal(2, 1);
        assertThat(second.total()).isEqualTo(3);
        assertThat(second.entries()).extracting(PlayerPointService.RankEntry::playerId)
                .containsExactly(2, 3);
        assertThat(second.entries()).extracting(PlayerPointService.RankEntry::rank)
                .containsExactly(1, 3);
        assertThat(service.rankingPageInternal(10, 99).entries()).isEmpty();
        assertThat(service.rankingSnapshotInternal(1)).hasSize(1);
    }

    @Test
    void duplicateRoundIdDoesNotAwardAgainEvenAfterRestart() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        Map<Integer, PlayerPointService.RoundStats> stats = Map.of(
                1, new PlayerPointService.RoundStats(true, true, 1234));

        PlayerPointService.SettlementResult first = service.settleInternal(
                "round-1", Map.of(1, 10), Map.of(1, "玩家"), stats, null);
        PlayerPointService.SettlementResult duplicate = service.settleInternal(
                "round-1", Map.of(1, 999), Map.of(1, "玩家"), stats, null);

        assertThat(first.duplicate()).isFalse();
        assertThat(first.totals()).containsEntry(1, 10);
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.totals()).containsEntry(1, 10);
        assertThat(service.summary(1)).isEqualTo(
                new PlayerPointService.PointSummary(10, 1, 1, 1, 1234));

        PlayerPointService restarted = new PlayerPointService(file);
        PlayerPointService.SettlementResult afterRestart = restarted.settleInternal(
                "round-1", Map.of(1, 999), Map.of(1, "玩家"), stats, null);
        assertThat(afterRestart.duplicate()).isTrue();
        assertThat(afterRestart.totals()).containsEntry(1, 10);
        assertThat(restarted.summary(1).points()).isEqualTo(10);
        assertThat(restarted.summary(1).validRounds()).isEqualTo(1);
    }

    @Test
    void samePhiraRecordCannotAwardPointsAcrossRoundsOrRestart() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        PlayerPointService.RoundStats stats = new PlayerPointService.RoundStats(true, true, 100, 42);

        service.settleInternal("round-1", Map.of(1, 100), Map.of(1, "玩家"), Map.of(1, stats), null);
        service.settleInternal("round-2", Map.of(1, 100), Map.of(1, "玩家"), Map.of(1, stats), null);

        assertThat(service.summary(1).points()).isEqualTo(100);
        assertThat(service.summary(1).validRounds()).isEqualTo(1);
        assertThat(service.isRecordSettledInternal(42)).isTrue();

        PlayerPointService restarted = new PlayerPointService(file);
        restarted.settleInternal("round-3", Map.of(1, 100), Map.of(1, "玩家"), Map.of(1, stats), null);
        assertThat(restarted.summary(1).points()).isEqualTo(100);
        assertThat(restarted.summary(1).validRounds()).isEqualTo(1);
    }

    @Test
    void journalsFullRoundRecordSoCrashBeforeArchiveCanRecover() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        RoundRecord record = new RoundRecord("round-crash", "room-a", 12, "谱面", 100, 200,
                List.of(new RoundRecord.PlayerResult(1, "玩家", 1, 900_000, 0.99, 0.01, 25, 0)));

        PlayerPointService.SettlementResult settled = service.settleInternal(
                record.id(), Map.of(1, 25), Map.of(1, "玩家"),
                Map.of(1, new PlayerPointService.RoundStats(true, true, 200)), record);

        assertThat(settled.needsArchive()).isTrue();
        assertThat(settled.roundRecord().results().get(0).totalPoints()).isEqualTo(25);

        PlayerPointService restarted = new PlayerPointService(file);
        assertThat(restarted.summary(1).points()).isEqualTo(25);
        assertThat(restarted.pendingRoundRecordsInternal()).containsExactly(settled.roundRecord());
        assertThat(restarted.isSettledInternal(record.id())).isTrue();
    }

    @Test
    void onlyValidParticipantsOrPlayersWithPointsAreRanked() {
        PlayerPointService service = new PlayerPointService(directory.resolve("points.json"));
        service.settleInternal("valid-round", Map.of(1, 0, 2, 0, 3, 5),
                Map.of(1, "有效零分", 2, "无效零分", 3, "有积分"),
                Map.of(1, new PlayerPointService.RoundStats(true, false, 500),
                        2, new PlayerPointService.RoundStats(false, true, 500),
                        3, new PlayerPointService.RoundStats(false, false, 0)), null);

        assertThat(service.summary(1).validRounds()).isEqualTo(1);
        assertThat(service.summary(1).wins()).isZero();
        assertThat(service.summary(2).validRounds()).isZero();
        assertThat(service.summary(2).wins()).isZero();
        assertThat(service.rankingPageInternal(10, 0).entries())
                .extracting(PlayerPointService.RankEntry::playerId).containsExactly(3, 1);
    }

    @Test
    void badImportTypeDoesNotFlushOverOrChangeMemory() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        service.settleInternal("committed", Map.of(1, 10), Map.of(1, "玩家"),
                Map.of(1, new PlayerPointService.RoundStats(true, false, 100)), null);
        service.addPointsBatchInternal(Map.of(1, 1), Map.of(1, "玩家"));
        byte[] originalFile = Files.readAllBytes(file);

        assertThatThrownBy(() -> service.importJsonInternal(
                "{\"version\":2,\"players\":{\"2\":{\"points\":\"bad\"}},\"settled_rounds\":{}}",
                true, () -> ""))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(originalFile);
        assertThat(service.summary(1).points()).isEqualTo(11);
        assertThat(service.isSettledInternal("committed")).isTrue();
    }

    @Test
    void importReplaceCommitsOnlyIncomingLegacyPoints() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        service.settleInternal("old-round", Map.of(1, 10), Map.of(1, "旧玩家"),
                Map.of(1, new PlayerPointService.RoundStats(true, false, 100)), null);

        PlayerPointService.TransferResult result = service.importJsonInternal(
                "{\"2\":{\"name\":\"新玩家\",\"points\":20}}", false, () -> "");

        assertThat(result.imported()).isEqualTo(1);
        assertThat(service.summary(1).points()).isZero();
        assertThat(service.summary(2).points()).isEqualTo(20);
        assertThat(service.isSettledInternal("old-round")).isFalse();
        PlayerPointService restarted = new PlayerPointService(file);
        assertThat(restarted.summary(1).points()).isZero();
        assertThat(restarted.summary(2).points()).isEqualTo(20);
    }

    @Test
    void importMergePreservesPlayersAndSettlementLedgerFromBothSides() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        service.settleInternal("existing-round", Map.of(1, 10), Map.of(1, "现有玩家"),
                Map.of(1, new PlayerPointService.RoundStats(true, false, 100)), null);
        String incoming = """
                {"version":2,"players":{"2":{"name":"导入玩家","points":20}},
                 "settled_rounds":{"imported-round":{"round_id":"imported-round",
                 "settled_at":200,"archived":true,"awarded_players":[
                 {"player_id":2,"name":"导入玩家","gained_points":20,"total_points":20,"record_id":42}]}}}
                """;

        PlayerPointService.TransferResult result = service.importJsonInternal(incoming, true, () -> "");

        assertThat(result.imported()).isEqualTo(2);
        assertThat(service.summary(1).points()).isEqualTo(10);
        assertThat(service.summary(2).points()).isEqualTo(20);
        assertThat(service.isSettledInternal("existing-round")).isTrue();
        assertThat(service.isSettledInternal("imported-round")).isTrue();
        assertThat(service.isRecordSettledInternal(42)).isTrue();
        PlayerPointService restarted = new PlayerPointService(file);
        assertThat(restarted.isSettledInternal("existing-round")).isTrue();
        assertThat(restarted.isSettledInternal("imported-round")).isTrue();
        assertThat(restarted.summary(2).points()).isEqualTo(20);
    }

    @Test
    void importMergeAcceptsTheServicesOwnVersion2RoundRecord() throws Exception {
        Path sourceFile = directory.resolve("source-points.json");
        PlayerPointService source = new PlayerPointService(sourceFile);
        RoundRecord record = new RoundRecord("journaled", "room-a", 1, "谱面", 100, 200,
                List.of(new RoundRecord.PlayerResult(1, "玩家", 1, 1000, 1.0, 0.0, 10, 10)));
        source.settleInternal(record.id(), Map.of(1, 10), Map.of(1, "玩家"),
                Map.of(1, new PlayerPointService.RoundStats(true, false, 200)), record);

        PlayerPointService target = new PlayerPointService(directory.resolve("target-points.json"));
        target.addPointsBatchInternal(Map.of(2, 5), Map.of(2, "目标玩家"));
        PlayerPointService.TransferResult result = target.importJsonInternal(
                Files.readString(sourceFile), true, () -> "");

        assertThat(result.imported()).isEqualTo(2);
        assertThat(target.summary(1).points()).isEqualTo(10);
        assertThat(target.summary(2).points()).isEqualTo(5);
        assertThat(target.isSettledInternal("journaled")).isTrue();
        assertThat(target.pendingRoundRecordsInternal()).containsExactly(record);
    }

    @Test
    void importRejectsDuplicateNumericPlayerIdsAndNullValues() throws Exception {
        Path file = directory.resolve("points.json");
        Files.writeString(file, "{\"1\":{\"name\":\"原玩家\",\"points\":10}}");
        PlayerPointService service = new PlayerPointService(file);
        byte[] originalFile = Files.readAllBytes(file);

        assertThatThrownBy(() -> service.importJsonInternal(
                "{\"1\":{\"points\":10},\"01\":{\"points\":20}}", true, () -> ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("重复玩家 ID");
        assertThatThrownBy(() -> service.importJsonInternal(
                "{\"version\":2,\"players\":null,\"settled_rounds\":{}}", true, () -> ""))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(Files.readAllBytes(file)).isEqualTo(originalFile);
        assertThat(service.summary(1).points()).isEqualTo(10);
    }

    @Test
    void concurrentImportMergeDoesNotOverwriteACommittedSettlement() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        CountDownLatch settlementCommitted = new CountDownLatch(1);
        AtomicReference<String> backupSnapshot = new AtomicReference<>();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<PlayerPointService.SettlementResult> settlement = executor.submit(() -> {
                PlayerPointService.SettlementResult result = service.settleInternal(
                        "concurrent-round", Map.of(1, 10), Map.of(1, "结算玩家"),
                        Map.of(1, new PlayerPointService.RoundStats(true, false, 100)), null);
                settlementCommitted.countDown();
                return result;
            });
            Future<PlayerPointService.TransferResult> transfer = executor.submit(() -> {
                assertThat(settlementCommitted.await(5, TimeUnit.SECONDS)).isTrue();
                return service.importJsonInternal("{\"2\":{\"name\":\"导入玩家\",\"points\":20}}",
                        true, () -> {
                            backupSnapshot.set(Files.readString(file));
                            return "backup";
                        });
            });

            assertThat(settlement.get(5, TimeUnit.SECONDS).duplicate()).isFalse();
            assertThat(transfer.get(5, TimeUnit.SECONDS).imported()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }

        assertThat(backupSnapshot.get()).contains("concurrent-round");
        assertThat(service.summary(1).points()).isEqualTo(10);
        assertThat(service.summary(2).points()).isEqualTo(20);
        assertThat(service.isSettledInternal("concurrent-round")).isTrue();
        PlayerPointService restarted = new PlayerPointService(file);
        assertThat(restarted.summary(1).points()).isEqualTo(10);
        assertThat(restarted.summary(2).points()).isEqualTo(20);
        assertThat(restarted.isSettledInternal("concurrent-round")).isTrue();
    }

    @Test
    void readOnlyQueriesDoNotCreatePlayerOrFile() throws Exception {
        Path file = directory.resolve("points.json");
        PlayerPointService service = new PlayerPointService(file);
        Player player = mock(Player.class);
        when(player.getId()).thenReturn(99);

        assertThat(service.summary(99).points()).isZero();
        assertThat(service.summary(player).rank()).isZero();
        assertThat(service.rankInternal(99)).isZero();
        assertThat(service.rankingPageInternal(10, 0).total()).isZero();
        assertThat(service.topRankingLinesInternal(10)).isEmpty();
        service.flushInternal();

        assertThat(service.summary(99)).isEqualTo(new PlayerPointService.PointSummary(0, 0, 0, 0, 0));
        assertThat(Files.exists(file)).isFalse();
    }
}
