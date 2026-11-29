package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class CyclePlanTest {
    private CyclePlan plan(String output, List<String> depends, String max) {
        return new CyclePlan("public", Path.of("/local/cycle"), CyclePlan.JSON.createObjectNode(),
            List.of(new CyclePlan.Stage("pull", "cloud_public_pull.py", List.of("--max-pages",max), List.of(output),depends)));
    }
    @Test void budgets_can_increase_without_replacing_input_identity() {
        assertThat(plan("out",List.of(),"1").identity()).isEqualTo(plan("out",List.of(),"10").identity());
        assertThat(plan("different",List.of(),"1").identity()).isNotEqualTo(plan("out",List.of(),"1").identity());
    }
    @Test void escaping_outputs_and_forward_dependencies_are_rejected() {
        assertThatThrownBy(() -> plan("../outside",List.of(),"1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plan("out",List.of("future"),"1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> plan("out",List.of(),"0").identity()).isInstanceOf(IllegalArgumentException.class);
    }
}
