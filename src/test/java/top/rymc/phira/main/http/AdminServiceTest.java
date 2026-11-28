package top.rymc.phira.main.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdminServiceTest {

    @TempDir
    Path directory;

    @Test
    void badImportTypesDoNotChangeFileOrMemory() throws Exception {
        Path file = directory.resolve("admins.json");
        AdminService service = new AdminService(file);
        service.importJsonInternal("[1,2]", false, () -> "");
        byte[] original = Files.readAllBytes(file);

        for (String document : List.of("{}", "[1,\"2\"]", "[1.5]", "[0]", "[-1]", "[null]")) {
            assertThatThrownBy(() -> service.importJsonInternal(document, true, () -> ""))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.readAllBytes(file)).isEqualTo(original);
            assertThat(service.getAdminsInternal()).containsExactly(1, 2);
        }
    }

    @Test
    void importReplaceDeduplicatesAndPersistsOnlyIncomingIds() throws Exception {
        Path file = directory.resolve("admins.json");
        AdminService service = new AdminService(file);
        service.importJsonInternal("[1,2]", false, () -> "");

        AdminService.TransferResult result = service.importJsonInternal("[4,3,4]", false, () -> "backup");

        assertThat(result).isEqualTo(new AdminService.TransferResult(2, "backup"));
        assertThat(service.getAdminsInternal()).containsExactly(3, 4);
        AdminService restarted = new AdminService(file);
        assertThat(restarted.getAdminsInternal()).containsExactly(3, 4);
    }

    @Test
    void importMergeUnionsIdsAndBackupSeesFlushedCurrentFile() throws Exception {
        Path file = directory.resolve("admins.json");
        AdminService service = new AdminService(file);
        service.importJsonInternal("[1,2]", false, () -> "");
        AtomicReference<String> backupSnapshot = new AtomicReference<>();

        AdminService.TransferResult result = service.importJsonInternal("[2,3]", true, () -> {
            backupSnapshot.set(Files.readString(file));
            return "backup";
        });

        assertThat(result.imported()).isEqualTo(3);
        assertThat(backupSnapshot.get()).contains("1").contains("2").doesNotContain("3");
        assertThat(service.getAdminsInternal()).containsExactly(1, 2, 3);
        assertThat(new AdminService(file).getAdminsInternal()).containsExactly(1, 2, 3);
    }
}
