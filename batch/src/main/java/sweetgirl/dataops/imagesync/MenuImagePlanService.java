package sweetgirl.dataops.imagesync;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService.CaptureResponseDto;
import sweetgirl.dataops.autoapply.AutomaticCandidate;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MenuCurrentValues;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnProperty(name="DATAOPS_IMAGE_SYNC_ENABLED", havingValue="true")
public class MenuImagePlanService {
    public record Hold(Long menuId, String name, String reason) {}
    public record Plan(String captureId, List<MenuImageSyncRequest> requests, List<Hold> holds, String reason) {}
    private final JdbcTemplate jdbc;
    private final AutomaticApplyQueryService captures;
    private final ServingReader serving;
    private final MenuImageEvidence evidence;
    private final StoreObservationBarrier barrier;
    private final ObjectMapper mapper;

    public MenuImagePlanService(DataSource source, AutomaticApplyQueryService captures, ServingReader serving,
            MenuImageEvidence evidence, StoreObservationBarrier barrier, ObjectMapper mapper) {
        jdbc = new JdbcTemplate(source);
        this.captures = captures;
        this.serving = serving;
        this.evidence = evidence;
        this.barrier = barrier;
        this.mapper = mapper;
    }

    public Plan plan(String captureId) {
        CaptureResponseDto capture = captures.findCapture(captureId);
        try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(capture.request().storeId())) {
            if (!captures.isLatestCapture(captureId)) return new Plan(captureId, List.of(), List.of(), "STALE_OBSERVATION");
            List<String> saved = jdbc.queryForList("SELECT plan::text FROM response_image_sync_plan WHERE capture_id=?", String.class, captureId);
            if (!saved.isEmpty()) return mapper.readValue(saved.get(0), Plan.class);
            Plan plan = prepare(capture);
            jdbc.update("INSERT INTO response_image_sync_plan(capture_id,plan) VALUES (?,CAST(? AS jsonb))", captureId, mapper.writeValueAsString(plan));
            return plan;
        }
    }

    private Plan prepare(CaptureResponseDto capture) {
        String id = capture.request().observationId();
        if (!capture.verified() || capture.request().source() != sweetgirl.dataops.sync.enums.SyncSource.NAVER
                || !List.of("READY", "PARTIAL").contains(capture.status())
                || capture.request().observedAt() == null || capture.request().observedAt().isBefore(OffsetDateTime.now().minusHours(6))) {
            return new Plan(id, List.of(), List.of(), "OBSERVATION_HELD");
        }
        MenuImageEvidence.Evidence original = evidence.parse(capture.request().payload(), capture.request().externalId());
        if (!original.complete()) return new Plan(id, List.of(), List.of(), "MENU_SOURCE_INCOMPLETE");
        Map<String,List<MenuImageEvidence.Menu>> byName = original.menus().stream().collect(Collectors.groupingBy(menu -> ReconcileService.menuKey(menu.name())));
        List<MenuCurrentValues> current = serving.findMenus(capture.request().storeId());
        Map<String,Long> counts = current.stream().collect(Collectors.groupingBy(menu -> ReconcileService.menuKey(menu.name()), Collectors.counting()));
        List<MenuImageSyncRequest> requests = new ArrayList<>();
        List<Hold> holds = new ArrayList<>();
        for (MenuCurrentValues menu : current) {
            if (menu.userAdded()) continue;
            String key = ReconcileService.menuKey(menu.name());
            List<MenuImageEvidence.Menu> matching = byName.getOrDefault(key,List.of());
            if (matching.isEmpty()) continue;
            if (matching.size() != 1 || counts.get(key) != 1) {
                holds.add(new Hold(menu.menuId(), menu.name(), "MENU_IDENTITY_AMBIGUOUS"));
                continue;
            }
            MenuImageEvidence.Menu source = matching.get(0);
            if (source.hold() != null) holds.add(new Hold(menu.menuId(),menu.name(),source.hold()));
            else requests.add(request(capture,menu.menuId(),menu.name(),false,source.urls()));
        }
        captures.findPlan(id).ifPresent(plan -> {
            for (AutomaticCandidate candidate : plan.candidates()) {
                if (!candidate.target().matches("menu\\.\\d+\\.removed") || captures.findProposal(candidate.proposalId()).status() != ProposalStatus.APPROVED) continue;
                long menuId = Long.parseLong(candidate.target().split("\\.")[1]);
                String name = mapper.readTree(candidate.oldValue()).path("name").asString(null);
                if (name != null) requests.add(request(capture,menuId,name,true,List.of()));
            }
        });
        return new Plan(id,List.copyOf(requests),List.copyOf(holds),null);
    }

    private MenuImageSyncRequest request(CaptureResponseDto capture,long menuId,String name,boolean deleted,List<String> urls) {
        UUID id = UUID.nameUUIDFromBytes(("dataops-menu-images-v1:" + capture.request().observationId() + ":" + menuId).getBytes(StandardCharsets.UTF_8));
        return new MenuImageSyncRequest(id,capture.request().storeId(),menuId,capture.request().externalId(),name,
            capture.request().observedAt(),deleted,urls);
    }
}
