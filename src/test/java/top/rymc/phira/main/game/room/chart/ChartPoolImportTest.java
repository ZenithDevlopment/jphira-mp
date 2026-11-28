package top.rymc.phira.main.game.room.chart;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.rymc.phira.main.game.room.chart.ChartPool.PoolSnapshot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChartPoolImportTest {

    @TempDir
    Path directory;

    @Test
    void badPoolFieldsDoNotChangeFileOrMemory() throws Exception {
        Path file = directory.resolve("chart-pools.json");
        ChartPool service = owner(file);
        service.importJsonInternal("{\"pools\":[{\"id\":1,\"chart_ids\":[11]}]}", false, () -> "");
        byte[] original = Files.readAllBytes(file);

        for (String document : List.of(
                "{\"pools\":{}}",
                "{\"pools\":[{\"id\":\"1\"}]}",
                "{\"pools\":[{\"id\":1},{\"id\":1}]}",
                "{\"pools\":[{\"id\":1,\"chart_ids\":[0]}]}",
                "{\"pools\":[{\"id\":1,\"chart_ids\":[\"11\"]}]}",
                "{\"pools\":[{\"id\":1,\"default\":\"true\"}]}",
                "{\"pools\":[{\"id\":1,\"size_limit\":\"many\"}]}",
                "{\"pools\":[{\"id\":1,\"submission_open\":1}]}")) {
            assertThatThrownBy(() -> service.importJsonInternal(document, true, () -> ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.readAllBytes(file)).isEqualTo(original);
            assertThat(service.listPoolsInternal()).extracting(PoolSnapshot::id).containsExactly(1);
            assertThat(service.findPoolInternal(1).chartIds()).containsExactly(11);
        }
    }

    @Test
    void importReplaceAcceptsLegacyOptionalFieldsAndDropsOldPools() throws Exception {
        Path file = directory.resolve("chart-pools.json");
        ChartPool service = owner(file);
        service.importJsonInternal("{\"pools\":[{\"id\":1,\"chart_ids\":[11]}]}", false, () -> "");

        ChartPool.TransferResult result = service.importJsonInternal(
                "{\"pools\":[{\"id\":0}]}", false, () -> "");

        assertThat(result.imported()).isEqualTo(1);
        PoolSnapshot replacement = service.findPoolInternal(0);
        assertThat(replacement).isNotNull();
        assertThat(replacement.chartIds()).isEmpty();
        assertThat(replacement.category()).isEqualTo(PoolCategory.MANUAL);
        assertThat(replacement.defaultFlag()).isFalse();
        assertThat(service.findPoolInternal(1)).isNull();
        assertThat(owner(file).listPoolsInternal()).extracting(PoolSnapshot::id).containsExactly(0);
    }

    @Test
    void importMergeKeepsOtherIdsAndIncomingPoolOverridesCurrent() throws Exception {
        Path file = directory.resolve("chart-pools.json");
        ChartPool service = owner(file);
        service.importJsonInternal("""
                {"pools":[
                  {"id":1,"chart_ids":[11],"category":"REGULAR","order":10},
                  {"id":2,"chart_ids":[22],"order":20}
                ]}
                """, false, () -> "");
        AtomicReference<String> backupSnapshot = new AtomicReference<>();

        ChartPool.TransferResult result = service.importJsonInternal("""
                {"pools":[{"id":1,"chart_ids":[99],"category":"TB",
                  "size_limit":5,"rounds_per_stay":2,"submission_open":true}]}
                """, true, () -> {
            backupSnapshot.set(Files.readString(file));
            return "backup";
        });

        assertThat(result.imported()).isEqualTo(2);
        assertThat(backupSnapshot.get()).contains("11").doesNotContain("99");
        assertThat(service.findPoolInternal(1)).isEqualTo(new PoolSnapshot(
                1, null, false, List.of(99), PoolCategory.TB, 5, 2, 0, true));
        assertThat(service.findPoolInternal(2).chartIds()).containsExactly(22);
        assertThat(owner(file).findPoolInternal(1).chartIds()).containsExactly(99);
    }

    private static ChartPool owner(Path file) throws Exception {
        ChartPool service = new ChartPool(file, file.resolveSibling("chart-info-cache.json"), false);
        service.loadPoolsOnlyInternal();
        return service;
    }
}
