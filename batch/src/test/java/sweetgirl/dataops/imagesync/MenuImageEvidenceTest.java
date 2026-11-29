package sweetgirl.dataops.imagesync;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class MenuImageEvidenceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final MenuImageEvidence evidence = new MenuImageEvidence(new MenuEvidenceParser(mapper), mapper);

    @Test
    void missingAndNullAreNotDeletionButExplicitEmptyArrayIs() {
        ObjectNode payload = payload();
        assertThat(evidence.parse(payload, "123").menus().get(0).hold()).isEqualTo("IMAGE_NOT_PROVIDED");
        ((ObjectNode)payload.path("Menu:a")).putNull("images");
        assertThat(evidence.parse(payload, "123").menus().get(0).hold()).isEqualTo("IMAGE_NOT_PROVIDED");
        ((ObjectNode)payload.path("Menu:a")).putArray("images");
        assertThat(evidence.parse(payload, "123").menus().get(0).hold()).isNull();
        assertThat(evidence.parse(payload, "123").menus().get(0).urls()).isEmpty();
    }

    @Test
    void onlyTargetListImagesAreIncluded() {
        ObjectNode payload = payload();
        ((ObjectNode)payload.path("Menu:a")).putArray("images").add("https://ldb-phinf.pstatic.net/photo.jpg");
        payload.set("Menu:orphan", mapper.readTree("""
            {"__typename":"Menu","id":"other","name":"다른 가게","images":["https://ldb-phinf.pstatic.net/other.jpg"]}
            """));
        MenuImageEvidence.Evidence result = evidence.parse(payload, "123");
        assertThat(result.complete()).isTrue();
        assertThat(result.menus()).hasSize(1);
        assertThat(result.menus().get(0).urls()).containsExactly("https://ldb-phinf.pstatic.net/photo.jpg");
    }

    @Test
    void partialWrongIdentityAndMalformedImagesPreserveExistingPhotos() {
        ObjectNode payload = payload();
        assertThat(evidence.parse(payload, "456").complete()).isFalse();
        ((ObjectNode)payload.path("Menu:a")).set("images", mapper.readTree("{\"unexpected\":[]}"));
        assertThat(evidence.parse(payload, "123").menus().get(0).hold()).isEqualTo("IMAGE_STRUCTURE_CHANGED");
        ObjectNode container = (ObjectNode)payload.path("ROOT_QUERY").properties().iterator().next().getValue().path("placeMenus");
        container.put("total", 2);
        assertThat(evidence.parse(payload, "123").complete()).isFalse();
    }

    @Test
    void unsupportedSourceIsHeldRatherThanTurnedIntoEmptyList() {
        ObjectNode payload = payload();
        ((ObjectNode)payload.path("Menu:a")).putArray("images").add("http://127.0.0.1/private");
        assertThat(evidence.parse(payload, "123").menus().get(0).hold()).isEqualTo("IMAGE_SOURCE_UNSUPPORTED");
    }

    private ObjectNode payload() {
        ObjectNode payload = mapper.createObjectNode();
        payload.putObject("ROOT_QUERY").set("placeDetail({\"input\":{\"id\":\"123\"}})", mapper.readTree("""
            {"placeMenus":{"items":[{"__ref":"Menu:a"}],"total":1}}
            """));
        payload.set("Menu:a", mapper.readTree("{\"__typename\":\"Menu\",\"id\":\"a\",\"name\":\"소금빵\"}"));
        return payload;
    }
}
