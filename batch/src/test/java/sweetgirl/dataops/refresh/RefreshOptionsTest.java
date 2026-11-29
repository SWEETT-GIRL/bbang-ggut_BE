package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RefreshOptionsTest {
    @Test
    void selected_stores_are_sorted_deduplicated_and_skip_unrelated_recovery() {
        RefreshOptions options = parse("--store-ids", "3,1,3", "--recovery-worker", "/tmp/recover.py");
        assertThat(options.selected()).containsExactly(1L, 3L);
        assertThat(options.recoveryWorker()).isNull();
        assertThat(parse("--recovery-worker", "/tmp/recover.py").recoveryWorker()).hasToString("/tmp/recover.py");
    }

    @ParameterizedTest
    @ValueSource(strings = {"--server", "--unknown"})
    void duplicate_and_unknown_options_are_rejected(String option) {
        assertThatThrownBy(() -> parse(option, "http://localhost:2"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid arguments");
    }

    @Test
    void missing_argument_value_is_rejected() {
        assertThatThrownBy(() -> parse("--chunk-size"))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid arguments");
    }

    @ParameterizedTest
    @CsvSource({"--limit,0", "--chunk-size,101", "--collection-workers,5",
        "--store-ids,-1", "--max-seconds,NaN", "--max-seconds,Infinity", "--max-seconds,0"})
    void invalid_scope_or_budget_is_rejected(String option, String value) {
        assertThatThrownBy(() -> parse(option, value)).isInstanceOf(IllegalArgumentException.class);
    }

    private RefreshOptions parse(String... additions) {
        List<String> arguments = new ArrayList<>(List.of("--run-id", UUID.randomUUID().toString(),
            "--server", "http://localhost:8090", "--work-dir", "/tmp/refresh-options-test",
            "--worker", "/tmp/refresh-options-test/worker.py"));
        arguments.addAll(List.of(additions));
        return RefreshOptions.parse(arguments.toArray(String[]::new));
    }
}
