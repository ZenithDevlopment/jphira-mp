package top.rymc.phira.main.game.record;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.rymc.phira.main.data.RoundRecord;
import top.rymc.phira.main.util.GsonUtil;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoundRecordServiceTest {

    @TempDir
    Path directory;

    @Test
    void appendIfAbsentUsesStableIdAndFilteredCountMatchesQuery() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        RoundRecord first = record("round-1", "room-a", 1);
        RoundRecord second = record("round-2", "room-a", 1, 2);
        RoundRecord third = record("round-3", "room-b", 2);

        assertThat(service.appendInternal(first)).isTrue();
        assertThat(service.appendInternal(second)).isTrue();
        assertThat(service.appendInternal(third)).isTrue();
        assertThat(service.appendInternal(first)).isFalse();
        assertThat(service.sizeInternal()).isEqualTo(3);

        assertThat(service.countInternal("room-a", 1)).isEqualTo(2);
        assertThat(service.countInternal("room-a", 2)).isEqualTo(1);
        assertThat(service.countInternal("room-b", null)).isEqualTo(1);
        assertThat(service.countInternal(null, null)).isEqualTo(3);
        assertThat(service.queryInternal(1, 1, "room-a", null))
                .extracting(RoundRecord::id).containsExactly("round-1");
        assertThat(service.queryInternal(0, 0, null, null)).isEmpty();

        assertThat(service.flushInternal()).isTrue();
        RoundRecordService restarted = new RoundRecordService(file);
        restarted.preloadInternal();
        assertThat(restarted.findInternal("round-2")).contains(second);
        assertThat(restarted.appendInternal(second)).isFalse();
        assertThat(restarted.countInternal("room-a", 1)).isEqualTo(2);
    }

    @Test
    void generatedIdDoesNotCollideWithLoadedRoundAtSameTimestamp() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        String firstId = service.nextIdInternal("room-a", 1234);
        service.appendInternal(record(firstId, "room-a", 1));
        assertThat(service.flushInternal()).isTrue();

        RoundRecordService restarted = new RoundRecordService(file);
        restarted.preloadInternal();
        String secondId = restarted.nextIdInternal("room-a", 1234);

        assertThat(secondId).isNotEqualTo(firstId);
        assertThat(restarted.findInternal(firstId)).isPresent();
    }

    @Test
    void badImportTypeOrIllegalRecordDoesNotChangeFileOrMemory() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        service.appendInternal(record("saved", "room-a", 1));
        assertThat(service.flushInternal()).isTrue();
        service.appendInternal(record("pending", "room-a", 2));
        byte[] originalFile = Files.readAllBytes(file);

        JsonObject wrongType = json(record("bad-type", "room-a", 1));
        wrongType.getAsJsonArray("results").get(0).getAsJsonObject()
                .addProperty("score", "not-a-number");
        JsonObject illegal = json(record("bad-time", "room-a", 1));
        illegal.addProperty("finished_at", 50);

        for (String document : List.of("[" + wrongType + "]", "[" + illegal + "]")) {
            assertThatThrownBy(() -> service.importJsonInternal(document, true, () -> ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.readAllBytes(file)).isEqualTo(originalFile);
            assertThat(service.findInternal("saved")).isPresent();
            assertThat(service.findInternal("pending")).isPresent();
            assertThat(service.sizeInternal()).isEqualTo(2);
        }
    }

    @Test
    void importReplaceAcceptsLegacyRecordWithoutAbortedField() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        service.appendInternal(record("old-1", "room-a", 1));
        service.appendInternal(record("old-2", "room-a", 2));
        assertThat(service.flushInternal()).isTrue();
        JsonObject replacement = json(record("replacement", "room-b", 3));
        replacement.remove("aborted");

        RoundRecordService.TransferResult result = service.importJsonInternal(
                "[" + replacement + "]", false, () -> "");

        assertThat(result.imported()).isEqualTo(1);
        assertThat(service.sizeInternal()).isEqualTo(1);
        assertThat(service.findInternal("old-1")).isEmpty();
        assertThat(service.findInternal("replacement"))
                .hasValueSatisfying(value -> assertThat(value.aborted()).isFalse());
        RoundRecordService restarted = new RoundRecordService(file);
        restarted.preloadInternal();
        assertThat(restarted.sizeInternal()).isEqualTo(1);
        assertThat(restarted.findInternal("replacement"))
                .hasValueSatisfying(value -> assertThat(value.aborted()).isFalse());
    }

    @Test
    void importMergeKeepsBothSidesAndDeduplicatesRepeatedRecordIds() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        RoundRecord existing = record("existing", "room-a", 1);
        RoundRecord firstIncoming = record("incoming", "room-a", 2);
        RoundRecord lastIncoming = record("incoming", "room-b", 3);
        service.appendInternal(existing);
        assertThat(service.flushInternal()).isTrue();

        RoundRecordService.TransferResult result = service.importJsonInternal(
                "[" + json(firstIncoming) + "," + json(lastIncoming) + "]",
                true, () -> "");

        assertThat(result.imported()).isEqualTo(2);
        assertThat(service.sizeInternal()).isEqualTo(2);
        assertThat(service.findInternal("existing")).contains(existing);
        assertThat(service.findInternal("incoming")).contains(lastIncoming);
        assertThat(arraySize(Files.readString(file))).isEqualTo(2);
        RoundRecordService restarted = new RoundRecordService(file);
        restarted.preloadInternal();
        assertThat(restarted.sizeInternal()).isEqualTo(2);
        assertThat(restarted.findInternal("incoming")).contains(lastIncoming);
    }

    @Test
    void concurrentImportMergeFlushesAndKeepsAnAppendedRecord() throws Exception {
        Path file = directory.resolve("round-records.json");
        RoundRecordService service = new RoundRecordService(file);
        RoundRecord appended = record("appended", "room-a", 1);
        RoundRecord imported = record("imported", "room-b", 2);
        CountDownLatch appendCompleted = new CountDownLatch(1);
        AtomicReference<String> backupSnapshot = new AtomicReference<>();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> append = executor.submit(() -> {
                boolean inserted = service.appendInternal(appended);
                appendCompleted.countDown();
                return inserted;
            });
            Future<RoundRecordService.TransferResult> transfer = executor.submit(() -> {
                assertThat(appendCompleted.await(5, TimeUnit.SECONDS)).isTrue();
                return service.importJsonInternal("[" + json(imported) + "]", true, () -> {
                    backupSnapshot.set(Files.readString(file));
                    return "backup";
                });
            });

            assertThat(append.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(transfer.get(5, TimeUnit.SECONDS).imported()).isEqualTo(2);
        } finally {
            executor.shutdownNow();
        }

        assertThat(backupSnapshot.get()).contains("appended");
        assertThat(service.findInternal("appended")).contains(appended);
        assertThat(service.findInternal("imported")).contains(imported);
        RoundRecordService restarted = new RoundRecordService(file);
        restarted.preloadInternal();
        assertThat(restarted.findInternal("appended")).contains(appended);
        assertThat(restarted.findInternal("imported")).contains(imported);
    }

    private static JsonObject json(RoundRecord record) {
        return GsonUtil.getGson().toJsonTree(record).getAsJsonObject();
    }

    private static int arraySize(String document) {
        return JsonParser.parseString(document).getAsJsonArray().size();
    }

    private static RoundRecord record(String id, String roomId, int... playerIds) {
        List<RoundRecord.PlayerResult> results = java.util.Arrays.stream(playerIds)
                .mapToObj(playerId -> new RoundRecord.PlayerResult(
                        playerId, "玩家" + playerId, 1, 1000, 1.0, 0.0, 10, 10))
                .toList();
        return new RoundRecord(id, roomId, 1, "谱面", 100, 200, results);
    }
}
