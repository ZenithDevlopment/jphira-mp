package top.rymc.phira.main.game.room.chart;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.rymc.phira.main.game.room.chart.SubmissionService.Status;
import top.rymc.phira.main.game.room.chart.SubmissionService.Submitter;
import top.rymc.phira.main.game.room.chart.SubmissionService.View;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SubmissionServiceImportTest {

    private static final String EXISTING = """
            {"submissions":[{
              "pool_id":1,"chart_id":11,"status":"APPROVED",
              "submitters":[{"user_id":7,"name":"旧投稿人","at":"2026-01-01T00:00:00Z"}],
              "created_at":"2026-01-01T00:00:00Z","reviewed_at":"2026-01-02T00:00:00Z",
              "reviewer_id":9,"reason":"旧理由"
            }]}
            """;

    @TempDir
    Path directory;

    @Test
    void badSubmissionFieldsDoNotChangeFileOrMemory() throws Exception {
        Path file = directory.resolve("submissions.json");
        SubmissionService service = owner(file);
        service.importJsonInternal(EXISTING, false, () -> "");
        byte[] original = Files.readAllBytes(file);

        for (String document : List.of(
                "{\"submissions\":{}}",
                "{\"submissions\":[{\"pool_id\":\"1\",\"chart_id\":11}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":0}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":11,\"status\":\"UNKNOWN\"}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":11,\"submitters\":{}}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":11,\"submitters\":[{\"user_id\":0,\"name\":\"甲\",\"at\":\"2026-01-01T00:00:00Z\"}]}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":11,\"submitters\":[{\"user_id\":7,\"name\":1,\"at\":\"2026-01-01T00:00:00Z\"}]}]}",
                "{\"submissions\":[{\"pool_id\":1,\"chart_id\":11,\"submitters\":[{\"user_id\":7,\"name\":\"甲\",\"at\":\"bad\"}]}]}")) {
            assertThatThrownBy(() -> service.importJsonInternal(document, true, () -> ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.readAllBytes(file)).isEqualTo(original);
            assertThat(service.listByPoolInternal(1, null)).containsExactly(view(Status.APPROVED, "旧投稿人", "旧理由"));
        }
    }

    @Test
    void importReplacePersistsOnlyIncomingSubmission() throws Exception {
        Path file = directory.resolve("submissions.json");
        SubmissionService service = owner(file);
        service.importJsonInternal(EXISTING, false, () -> "");

        SubmissionService.TransferResult result = service.importJsonInternal("""
                {"submissions":[{"pool_id":2,"chart_id":22,"status":"PENDING",
                  "submitters":[{"user_id":8,"name":"新投稿人","at":"2026-02-01T00:00:00Z"}]}]}
                """, false, () -> "");

        assertThat(result.imported()).isEqualTo(1);
        assertThat(service.listByPoolInternal(1, null)).isEmpty();
        assertThat(service.listByPoolInternal(2, null)).singleElement().satisfies(value -> {
            assertThat(value.status()).isEqualTo(Status.PENDING);
            assertThat(value.submitters()).extracting(Submitter::name).containsExactly("新投稿人");
        });
        assertThat(owner(file).listByPoolInternal(2, null)).hasSize(1);
    }

    @Test
    void importMergeUsesCompositeKeyAndIncomingRowKeepsItsSubmitterAndStatus() throws Exception {
        Path file = directory.resolve("submissions.json");
        SubmissionService service = owner(file);
        service.importJsonInternal(EXISTING, false, () -> "");
        AtomicReference<String> backupSnapshot = new AtomicReference<>();

        SubmissionService.TransferResult result = service.importJsonInternal("""
                {"submissions":[
                  {"pool_id":1,"chart_id":11,"status":"REJECTED",
                   "submitters":[{"user_id":8,"name":"新投稿人","at":"2026-02-01T00:00:00Z"}],
                   "reviewed_at":"2026-02-02T00:00:00Z","reviewer_id":10,"reason":"新理由"},
                  {"pool_id":1,"chart_id":12,"status":"PENDING",
                   "submitters":[{"user_id":7,"name":"另一张","at":"2026-02-01T00:00:00Z"}]}
                ]}
                """, true, () -> {
            backupSnapshot.set(Files.readString(file));
            return "backup";
        });

        assertThat(result.imported()).isEqualTo(2);
        assertThat(backupSnapshot.get()).contains("旧投稿人").doesNotContain("新投稿人");
        List<View> pool = service.listByPoolInternal(1, null);
        assertThat(pool).hasSize(2);
        assertThat(pool.get(0).status()).isEqualTo(Status.REJECTED);
        assertThat(pool.get(0).submitters()).extracting(Submitter::userId).containsExactly(8);
        assertThat(pool.get(0).submitters()).extracting(Submitter::name).containsExactly("新投稿人");
        assertThat(pool.get(0).reviewerId()).isEqualTo(10);
        assertThat(pool.get(0).reason()).isEqualTo("新理由");
        assertThat(pool.get(0).createdAt()).isNull();
        assertThat(pool.get(0).reviewedAt()).isEqualTo(OffsetDateTime.parse("2026-02-02T00:00:00Z"));
        assertThat(pool.get(1).chartId()).isEqualTo(12);
        assertThat(owner(file).listByPoolInternal(1, null)).containsExactlyElementsOf(pool);
    }

    private static SubmissionService owner(Path file) {
        SubmissionService service = new SubmissionService(file, false);
        service.preloadInternal();
        return service;
    }

    private static View view(Status status, String submitterName, String reason) {
        return new View(1, 11, status,
                List.of(new Submitter(7, submitterName, OffsetDateTime.parse("2026-01-01T00:00:00Z"))),
                OffsetDateTime.parse("2026-01-01T00:00:00Z"),
                OffsetDateTime.parse("2026-01-02T00:00:00Z"), 9, reason);
    }
}
