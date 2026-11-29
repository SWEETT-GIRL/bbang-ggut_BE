package sweetgirl.dataops.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import sweetgirl.dataops.autoapply.AutomaticApplyQueryService;
import sweetgirl.dataops.autoapply.AutomaticCandidate;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MenuCurrentValues;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.snapshot.dto.request.SnapshotSubmitRequest;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import sweetgirl.dataops.sync.enums.SyncSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@EnabledIfEnvironmentVariable(named="DATAOPS_IMAGE_PLAN_TEST_URL",matches="jdbc:postgresql://127.0.0.1:25488/image_plan_test")
class MenuImagePlanPostgresTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private MenuImagePlanService service;
    private AutomaticApplyQueryService captures;
    private ServingReader serving;
    private ObjectNode payload;

    @BeforeEach void setup() {
        DriverManagerDataSource source = new DriverManagerDataSource(System.getenv("DATAOPS_IMAGE_PLAN_TEST_URL"), "postgres", "");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        assertThat(jdbc.queryForObject("SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()",String.class))
            .isEqualTo("dataops-image-plan-disposable");
        jdbc.execute("DROP SCHEMA public CASCADE");
        jdbc.execute("CREATE SCHEMA public");
        jdbc.execute("CREATE TABLE response_capture(capture_id varchar(80) PRIMARY KEY)");
        jdbc.update("INSERT INTO response_capture VALUES('capture')");
        new ResourceDatabasePopulator(new ClassPathResource("db/dataops-migration/V20261130110000__response_image_sync_plan.sql")).execute(source);
        captures = mock(AutomaticApplyQueryService.class);
        serving = mock(ServingReader.class);
        service = new MenuImagePlanService(source,captures,serving,new MenuImageEvidence(new MenuEvidenceParser(mapper),mapper),
            new StoreObservationBarrier(source,source),mapper);
        payload = mapper.createObjectNode();
        payload.putObject("ROOT_QUERY").set("placeDetail({\"input\":{\"id\":\"123\"}})",mapper.readTree("""
            {"placeMenus":{"items":[{"__ref":"Menu:a"}],"total":1}}
            """));
        payload.set("Menu:a",mapper.readTree("""
            {"__typename":"Menu","id":"a","name":"소금빵","images":["https://ldb-phinf.pstatic.net/photo.jpg"]}
            """));
        capture("READY");
        when(captures.isLatestCapture("capture")).thenReturn(true);
        when(captures.findPlan("capture")).thenReturn(Optional.empty());
        when(serving.findMenus(1)).thenReturn(List.of(menu(10,"소금빵")));
    }

    @Test void durablePlanKeepsIdentityAcrossRestartAndServingChanges() {
        MenuImagePlanService.Plan first = service.plan("capture");
        assertThat(first.requests()).hasSize(1);
        assertThat(first.requests().get(0).sourceUrls()).containsExactly("https://ldb-phinf.pstatic.net/photo.jpg");
        when(serving.findMenus(1)).thenReturn(List.of(menu(99,"소금빵")));
        assertThat(service.plan("capture")).isEqualTo(first);
    }

    @Test void ambiguousNamesCannotAttachPhotosToWrongMenu() {
        when(serving.findMenus(1)).thenReturn(List.of(menu(10,"소금빵"),menu(11,"소금 빵")));
        MenuImagePlanService.Plan plan = service.plan("capture");
        assertThat(plan.requests()).isEmpty();
        assertThat(plan.holds()).hasSize(2).allMatch(hold -> hold.reason().equals("MENU_IDENTITY_AMBIGUOUS"));
    }

    @Test void missingImagesPreserveWhileConfirmedRemovalIsRequested() {
        ((ObjectNode)payload.path("Menu:a")).remove("images");
        when(captures.findPlan("capture")).thenReturn(Optional.of(new AutomaticApplyQueryService.PlanResponseDto("v1",
            List.of(new AutomaticCandidate(20,"menu.12.removed","{\"name\":\"단팥빵\"}",null,ProvenanceSource.NAVER)), mapper.createObjectNode())));
        when(captures.findProposal(20)).thenReturn(new AutomaticApplyQueryService.ProposalStateResponseDto(20,ProposalStatus.APPROVED,"VALIDATED"));
        MenuImagePlanService.Plan plan = service.plan("capture");
        assertThat(plan.holds()).singleElement().satisfies(hold -> assertThat(hold.reason()).isEqualTo("IMAGE_NOT_PROVIDED"));
        assertThat(plan.requests()).singleElement().satisfies(request -> {
            assertThat(request.menuId()).isEqualTo(12);
            assertThat(request.deleted()).isTrue();
            assertThat(request.sourceUrls()).isEmpty();
        });
    }

    @Test void heldOrStaleObservationDoesNotDispatchImages() {
        capture("HELD");
        assertThat(service.plan("capture").requests()).isEmpty();
        when(captures.isLatestCapture("capture")).thenReturn(false);
        assertThat(service.plan("capture").reason()).isEqualTo("STALE_OBSERVATION");
    }

    private void capture(String status) {
        SnapshotSubmitRequest request = new SnapshotSubmitRequest(1L,SyncSource.NAVER,payload,null,"capture","123",OffsetDateTime.now(),1L);
        when(captures.findCapture("capture")).thenReturn(new AutomaticApplyQueryService.CaptureResponseDto(request,true,status,
            mapper.createObjectNode().put("assessment",status),"digest"));
    }

    private MenuCurrentValues menu(long id,String name) {
        return new MenuCurrentValues(id,name,1000,null,false,null,null);
    }
}
