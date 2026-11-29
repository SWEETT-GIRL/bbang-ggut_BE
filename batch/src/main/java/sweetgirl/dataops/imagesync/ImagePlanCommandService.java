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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.StoreImageSyncRequest;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService.CaptureResponseDto;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService;
import sweetgirl.dataops.autoapply.AutomaticCandidate;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MenuCurrentValues;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnProperty(name="DATAOPS_IMAGE_SYNC_ENABLED", havingValue="true")
public class ImagePlanCommandService {
    public record Hold(Long menuId, String name, String reason) {}
    public record StoreHold(long storeId, String reason) {}
    public record PlanResponseDto(String captureId, List<MenuImageSyncRequest> requests, List<Hold> holds, String reason,
            List<StoreImageSyncRequest> storeRequests, List<StoreHold> storeHolds) {
        public PlanResponseDto {
            storeRequests = storeRequests == null ? List.of() : List.copyOf(storeRequests);
            storeHolds = storeHolds == null ? List.of() : List.copyOf(storeHolds);
        }
        public PlanResponseDto(String captureId, List<MenuImageSyncRequest> requests, List<Hold> holds, String reason) {
            this(captureId, requests, holds, reason, List.of(), List.of());
        }
    }
    private final JdbcTemplate jdbc;
    private final AutomaticApplyQueryService captures;
    private final ServingReader serving;
    private final MenuImageEvidence evidence;
    private final StoreObservationBarrier barrier;
    private final ObjectMapper mapper;
    private final StoreImageEvidence storeEvidence;
    private final TransactionTemplate transaction;

    public ImagePlanCommandService(DataSource source, AutomaticApplyQueryService captures, ServingReader serving,
            MenuImageEvidence evidence, StoreObservationBarrier barrier, ObjectMapper mapper, StoreImageEvidence storeEvidence, PlatformTransactionManager manager) {
        jdbc = new JdbcTemplate(source);
        this.captures = captures;
        this.serving = serving;
        this.evidence = evidence;
        this.barrier = barrier;
        this.mapper = mapper;
        this.storeEvidence = storeEvidence;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(propagation=Propagation.NOT_SUPPORTED)
    public PlanResponseDto plan(String captureId) {
        CaptureResponseDto capture = captures.findCapture(captureId);
        try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(capture.request().storeId())) {
            return transaction.execute(status -> {
                List<String> saved = jdbc.queryForList("SELECT plan::text FROM response_image_sync_plan WHERE capture_id=?", String.class, captureId);
                // 이미 제출한 요청은 더 최신 관측이 생겨도 완료와 파일 정리를 끝까지 추적한다.
                if (!saved.isEmpty()) return mapper.readValue(saved.get(0), PlanResponseDto.class);
                if (!captures.isLatestCapture(captureId)) return new PlanResponseDto(captureId, List.of(), List.of(), "STALE_OBSERVATION");
                PlanResponseDto plan = prepare(capture);
                scope.assertHeld();
                jdbc.update("INSERT INTO response_image_sync_plan(capture_id,plan) VALUES (?,CAST(? AS jsonb))", captureId, mapper.writeValueAsString(plan));
                return plan;
            });
        }
    }

    private PlanResponseDto prepare(CaptureResponseDto capture) {
        String id = capture.request().observationId();
        if (!capture.verified() || capture.request().source() != sweetgirl.dataops.sync.enums.SyncSource.NAVER
                || !List.of("READY", "PARTIAL").contains(capture.status())
                || capture.request().observedAt() == null || capture.request().observedAt().isBefore(OffsetDateTime.now().minusHours(6))) {
            return new PlanResponseDto(id, List.of(), List.of(), "OBSERVATION_HELD");
        }
        PlanResponseDto menus = menus(capture);
        StoreImageEvidence.Evidence photos = storeEvidence.parse(capture.request().payload(), capture.request().externalId());
        long storeId = capture.request().storeId();
        List<StoreImageSyncRequest> stores = new ArrayList<>();
        List<StoreHold> storeHolds = new ArrayList<>();
        if (photos.hold() != null) storeHolds.add(new StoreHold(storeId, photos.hold()));
        else {
            UUID requestId = UUID.nameUUIDFromBytes(("dataops-store-images-v1:" + id + ":" + storeId).getBytes(StandardCharsets.UTF_8));
            stores.add(new StoreImageSyncRequest(requestId, storeId, capture.request().externalId(), capture.request().observedAt(), photos.urls(), photos.complete()));
        }
        return new PlanResponseDto(id, menus.requests(), menus.holds(), menus.reason(), List.copyOf(stores), List.copyOf(storeHolds));
    }

    private PlanResponseDto menus(CaptureResponseDto capture) {
        String id = capture.request().observationId();
        MenuImageEvidence.Evidence original = evidence.parse(capture.request().payload(), capture.request().externalId());
        if (!original.complete()) return new PlanResponseDto(id, List.of(), List.of(), "MENU_SOURCE_INCOMPLETE");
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
        return new PlanResponseDto(id,List.copyOf(requests),List.copyOf(holds),null);
    }

    private MenuImageSyncRequest request(CaptureResponseDto capture,long menuId,String name,boolean deleted,List<String> urls) {
        UUID id = UUID.nameUUIDFromBytes(("dataops-menu-images-v1:" + capture.request().observationId() + ":" + menuId).getBytes(StandardCharsets.UTF_8));
        return new MenuImageSyncRequest(id,capture.request().storeId(),menuId,capture.request().externalId(),name,
            capture.request().observedAt(),deleted,urls);
    }
}
