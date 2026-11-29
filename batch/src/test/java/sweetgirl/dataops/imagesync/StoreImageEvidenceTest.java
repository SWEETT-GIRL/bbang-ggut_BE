package sweetgirl.dataops.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class StoreImageEvidenceTest {
    private final ObjectMapper mapper=new ObjectMapper();
    private final StoreImageEvidence evidence=new StoreImageEvidence(new MenuEvidenceParser(mapper),mapper);

    @Test void actualCapturedPartialVisitorPhotosDoNotDeleteOwnerPhotos() throws Exception {
        try (java.io.InputStream input=new ClassPathResource("fixtures/apollo_state_lemoment_465987.json").getInputStream()) {
            StoreImageEvidence.Evidence result=evidence.parse(mapper.readTree(input),"2008297455");
            assertThat(result.hold()).isEqualTo("STORE_IMAGE_LIST_PARTIAL");
            assertThat(result.complete()).isFalse();
        }
        try (java.io.InputStream input=new ClassPathResource("fixtures/apollo_state_place_menus_1439400670.json").getInputStream()) {
            StoreImageEvidence.Evidence result=evidence.parse(mapper.readTree(input),"1439400670");
            assertThat(result.hold()).isNull();
            assertThat(result.urls()).isEmpty();
            assertThat(result.complete()).isTrue();
        }
    }

    @Test void targetReferencedOwnerPhotosAreUsedButOrphansAndVisitorPhotosAreIgnored() {
        ObjectNode payload=payload(2);
        payload.set("orphan",photo("orphan","business","https://ldb-phinf.pstatic.net/orphan"));
        StoreImageEvidence.Evidence result=evidence.parse(payload,"123");
        assertThat(result.urls()).containsExactly("https://ldb-phinf.pstatic.net/owner");
        assertThat(result.complete()).isTrue();
        assertThat(evidence.parse(payload,"999").hold()).isEqualTo("STORE_IDENTITY_UNVERIFIED");
    }

    @Test void partialOwnerListAllowsUpsertWithoutMissingDeletion() {
        StoreImageEvidence.Evidence result=evidence.parse(payload(30),"123");
        assertThat(result.urls()).hasSize(1);
        assertThat(result.complete()).isFalse();
        assertThat(result.hold()).isNull();
    }

    @Test void absentNullMalformedAndUnsupportedSourcesPreserveImages() {
        ObjectNode payload=payload(2);
        ObjectNode root=(ObjectNode)payload.path("ROOT_QUERY").properties().iterator().next().getValue();
        root.remove("topPhotos");
        assertThat(evidence.parse(payload,"123").hold()).isEqualTo("IMAGE_NOT_PROVIDED");
        root.putNull("topPhotos");
        assertThat(evidence.parse(payload,"123").hold()).isEqualTo("IMAGE_NOT_PROVIDED");
        root.put("topPhotos","changed");
        assertThat(evidence.parse(payload,"123").hold()).isEqualTo("IMAGE_STRUCTURE_CHANGED");
        payload=payload(2);
        ((ObjectNode)payload.path("owner")).put("originalUrl","https://pup-review-phinf.pstatic.net/review");
        assertThat(evidence.parse(payload,"123").hold()).isEqualTo("IMAGE_SOURCE_UNSUPPORTED");
    }

    @Test void malformedSiblingRootDoesNotBreakEitherParser() {
        ObjectNode payload=payload(2);
        ((ObjectNode)payload.path("ROOT_QUERY")).putObject("placeDetail({invalid})");
        assertThat(evidence.parse(payload,"123").urls()).hasSize(1);
        ObjectNode root=(ObjectNode)payload.path("ROOT_QUERY").properties().iterator().next().getValue();
        root.set("placeMenus",mapper.readTree("{\"items\":[],\"total\":0}"));
        assertThat(new MenuImageEvidence(new MenuEvidenceParser(mapper),mapper).parse(payload,"123").complete()).isTrue();
    }

    private ObjectNode payload(int total) {
        ObjectNode payload=mapper.createObjectNode();
        ObjectNode root=payload.putObject("ROOT_QUERY").putObject("placeDetail({\"input\":{\"id\":\"123\"}})");
        ObjectNode photos=root.putObject("topPhotos").put("__typename","PlaceDetailTopPhotos").put("total",total);
        photos.putArray("items").addObject().put("__ref","owner");
        ((tools.jackson.databind.node.ArrayNode)photos.path("items")).addObject().put("__ref","visitor");
        payload.set("owner",photo("owner","business","https://ldb-phinf.pstatic.net/owner"));
        payload.set("visitor",photo("visitor","visitor","https://pup-review-phinf.pstatic.net/review"));
        return payload;
    }
    private ObjectNode photo(String id,String source,String url) {
        return mapper.createObjectNode().put("__typename","PlaceDetailTopPhotoItem").put("id",id)
            .put("mediaFormat","image").put("mediaSource",source).put("originalUrl",url);
    }
}
