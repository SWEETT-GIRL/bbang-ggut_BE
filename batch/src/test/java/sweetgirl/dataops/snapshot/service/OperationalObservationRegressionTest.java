package sweetgirl.dataops.snapshot.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static sweetgirl.dataops.snapshot.dto.response.MenuSourceAvailability.State.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import sweetgirl.dataops.autoapply.AutomaticApplyPolicy;
import sweetgirl.dataops.autoapply.AutomaticCandidate;
import sweetgirl.dataops.proposal.dto.response.ChangeProposalResponse;
import sweetgirl.dataops.proposal.entity.ChangeProposal;
import sweetgirl.dataops.proposal.enums.ProposalProducer;
import sweetgirl.dataops.proposal.repository.ChangeProposalRepository;
import sweetgirl.dataops.proposal.service.ProposalCommandService;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.enums.ReconcileMode;
import sweetgirl.dataops.reconcile.policy.BeverageFilter;
import sweetgirl.dataops.reconcile.policy.MenuCategoryClassifier;
import sweetgirl.dataops.reconcile.policy.MergePolicy;
import sweetgirl.dataops.reconcile.repository.StoreFieldProvenanceRepository;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MenuCurrentValues;
import sweetgirl.dataops.serving.dto.StoreCurrentValues;
import sweetgirl.dataops.signal.service.StoreSignalService;
import sweetgirl.dataops.snapshot.dto.request.SnapshotSubmitRequest;
import sweetgirl.dataops.snapshot.dto.response.SnapshotSubmitResponse;
import sweetgirl.dataops.snapshot.parser.BusinessHourRow;
import sweetgirl.dataops.snapshot.parser.BusinessHoursParser;
import sweetgirl.dataops.snapshot.parser.MenuEvidenceParser;
import sweetgirl.dataops.snapshot.parser.NaverPlaceParser;
import sweetgirl.dataops.snapshot.parser.ParsedMenu;
import sweetgirl.dataops.snapshot.parser.ParsedPlace;
import sweetgirl.dataops.snapshot.parser.StoreSignalParser;
import sweetgirl.dataops.snapshot.repository.PlaceSnapshotRepository;
import sweetgirl.dataops.sync.entity.StoreSyncState;
import sweetgirl.dataops.sync.enums.SyncSource;
import sweetgirl.dataops.sync.enums.SyncTier;
import sweetgirl.dataops.sync.repository.StoreSyncStateRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

class OperationalObservationRegressionTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private final NaverPlaceParser parser = new NaverPlaceParser();
	private final BusinessHoursParser hoursParser = new BusinessHoursParser();
	private final ResponseDiagnostics diagnostics = new ResponseDiagnostics(mapper, parser, hoursParser,
		new MenuEvidenceParser(mapper));

	@Test
	void 실제_관측은_기존_보류_두_건과_부분_처리_세_건의_근거를_보존한다() throws Exception {
		List<JsonNode> captures = captures();
		assertThat(captures).hasSize(5);
		assertThat(captures).extracting(capture -> capture.path("receipt").path("assessment").asString())
			.containsExactlyInAnyOrder("HELD", "HELD", "PARTIAL", "PARTIAL", "PARTIAL");
		assertThat(captures).allSatisfy(capture -> {
			assertThat(capture.path("originalPayloadSha256").asString()).matches("[a-f0-9]{64}");
			assertThat(capture.path("projection").isMissingNode()).isFalse();
			assertThat(capture.path("captureId").asString()).isNotBlank();
		});
	}

	@Test
	void 베토벤_원본에서_카페_시간만_자동_후보로_만들고_마감주문과_뮤직홀_시간은_쓰지_않는다() throws Exception {
		JsonNode capture = capture(1002L);
		SnapshotSubmitRequest request = request(capture);
		ResponseDiagnostics.Report report = diagnostics.inspect(request);
		assertThat(report.assessment()).isEqualTo("READY");
		assertThat(report.held()).isFalse();
		ParsedPlace parsed = ResponseDiagnostics.parsePreservingInput(parser, request.payload());
		List<BusinessHourRow> expected = cafeHours();
		assertThat(hoursParser.parse(parsed.businessHoursRaw())).containsExactlyElementsOf(expected);

		AutomaticHarness automatic = automaticHarness(request.storeId(), parsed);
		List<AutomaticCandidate> candidates = automatic.reconcile(request.storeId(), parsed, report);
		AutomaticCandidate hours = candidates.stream().filter(candidate -> candidate.target().equals("store.business_hours"))
			.findFirst().orElseThrow();
		assertThat(mapper.readTree(hours.newValue()).size()).isEqualTo(7);
		assertThat(hours.newValue()).doesNotContain("19:30", "20:30", "11:00");
		assertThatCode(() -> automatic.verify(request.storeId(), hours)).doesNotThrowAnyException();

		JsonNode reordered = request.payload().deepCopy();
		ArrayNode blocks = (ArrayNode)field(root(reordered), "newBusinessHours");
		JsonNode first = blocks.get(0);
		blocks.set(0, blocks.get(1));
		blocks.set(1, first);
		SnapshotSubmitRequest reverseRequest = new SnapshotSubmitRequest(request.storeId(), request.source(), reordered,
			null, request.observationId(), request.externalId(), request.observedAt(), request.attemptSeq());
		assertThat(diagnostics.inspect(reverseRequest).assessment()).isEqualTo("READY");
		assertThat(hoursParser.parse(parser.parse(reordered).businessHoursRaw())).containsExactlyElementsOf(expected);
	}

	@Test
	void 아덴_원본의_불일치_한_메뉴만_격리하고_정상_빵_후보는_자동_검증을_통과한다() throws Exception {
		JsonNode capture = capture(1001L);
		SnapshotSubmitRequest request = request(capture);
		JsonNode original = request.payload().deepCopy();
		JsonNode baemin = resolve(request.payload(), field(root(request.payload()), "baemin"));
		assertThat(baemin.path("menus").size()).isEqualTo(67);
		assertThat(baemin.path("menuGroups").size()).isEqualTo(14);
		List<String> rootIds = new ArrayList<>();
		for (JsonNode menu : baemin.path("menus")) rootIds.add(resolve(request.payload(), menu).path("id").asString());
		assertThat(rootIds).contains("700000006").doesNotContain("700000068");
		ResponseDiagnostics.Report report = diagnostics.inspect(request);
		assertThat(report.assessment()).isEqualTo("PARTIAL");
		assertThat(report.held()).isFalse();
		assertThat(report.menuAllowed()).isFalse();
		assertThat(report.baeminAllowed()).isTrue();
		assertThat(report.menuSources().naver()).isEqualTo(NOT_PROVIDED);
		assertThat(report.menuSources().baemin()).isEqualTo(AVAILABLE);
		assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code)
			.containsExactlyInAnyOrder("MENU_INCOMPLETE", "BAEMIN_GROUP_MEMBER_QUARANTINED");
		assertThat(report.issues().stream().filter(issue -> issue.code().equals("BAEMIN_GROUP_MEMBER_QUARANTINED")))
			.singleElement().satisfies(issue -> assertThat(issue.path()).isEqualTo("baemin.menuGroups[].menus"));
		ParsedPlace parsed = ResponseDiagnostics.parsePreservingInput(parser, request.payload());
		assertThat(parsed.baeminMenus()).hasSize(67);
		assertThat(parsed.baeminMenus().stream().filter(menu -> menu.name().equals("썸타는 베리(ONLY ICE)")))
			.hasSize(1);

		AutomaticHarness automatic = automaticHarness(request.storeId(), parsed);
		List<AutomaticCandidate> candidates = automatic.reconcile(request.storeId(), parsed, report);
		List<AutomaticCandidate> menuCandidates = candidates.stream()
			.filter(candidate -> candidate.target().startsWith("menu.")).toList();
		assertThat(menuCandidates).hasSize(12).allSatisfy(candidate -> {
			assertThat(candidate.target()).startsWith("menu.add.");
			assertThat(candidate.source()).isEqualTo(ProvenanceSource.BAEMIN);
			assertThatCode(() -> automatic.verify(request.storeId(), candidate)).doesNotThrowAnyException();
		});
		List<String> menuNames = menuCandidates.stream()
			.map(candidate -> mapper.readTree(candidate.newValue()).path("name").asString()).toList();
		assertThat(menuNames).containsExactlyInAnyOrder("빨미까레", "[추천] 초코도넛(1개)", "모카번", "휘낭시에",
			"마들렌", "[아덴] 브라우니(1개)", "[아덴]초코스모어쿠키(1)", "글레이즈드도넛", "순수우유마카롱",
			"초코마카롱(원형모양)", "블루베리마카롱", "인절미컵빙수(ONLY ICE)")
			.doesNotContain("썸타는 베리(ONLY ICE)", "초코 퍼지(ONLY ICE)", "그린 슈패너(ONLY ICE)",
				"패키지 박스(선물박스)");
		assertThat(menuNames).noneMatch(name -> name.contains("아메리카노") || name.contains("카페라떼"));
		AutomaticApplyPolicy policy = new AutomaticApplyPolicy(mapper);
		for (ParsedMenu drink : parsed.baeminMenus().stream().filter(menu -> List.of("썸타는 베리(ONLY ICE)",
			"초코 퍼지(ONLY ICE)", "그린 슈패너(ONLY ICE)").contains(menu.name())).toList()) {
			String value = mapper.writeValueAsString(Map.of("name", drink.name(), "price", 4500,
				"description", drink.description()));
			ChangeProposal proposal = ChangeProposal.builder().storeId(request.storeId()).target("menu.add.signature")
				.newValue(value).source(ProvenanceSource.BAEMIN).producer(ProposalProducer.NAVER_SNAPSHOT_RECONCILE).build();
			ReflectionTestUtils.setField(proposal, "id", 1L);
			AutomaticCandidate candidate = new AutomaticCandidate(1L, proposal.getTarget(), null, value, ProvenanceSource.BAEMIN);
			assertThatThrownBy(() -> policy.verify(proposal, candidate, request.storeId(), Map.of()))
				.hasMessage("MENU_POLICY_REVIEW_REQUIRED");
		}
		assertThat(request.payload()).isEqualTo(original);
	}

	@Test
	void 메뉴_미제공_세_원본은_메뉴_후보_없이_기존_기준값과_정기_재수집을_유지한다() throws Exception {
		for (Long storeId : List.of(1003L, 1004L, 1005L)) {
			SnapshotSubmitRequest request = request(capture(storeId));
			ResponseDiagnostics.Report report = diagnostics.inspect(request);
			assertThat(report.assessment()).isEqualTo("PARTIAL");
			assertThat(report.issues()).extracting(ResponseDiagnostics.Issue::code).containsExactly("MENU_INCOMPLETE");
			assertThat(report.menuSources().naver()).isEqualTo(NOT_PROVIDED);
			assertThat(report.menuSources().baemin()).isEqualTo(NOT_PROVIDED);
			ParsedPlace parsed = ResponseDiagnostics.parsePreservingInput(parser, request.payload());
			AutomaticHarness automatic = automaticHarness(storeId, parsed);
			assertThat(automatic.reconcile(storeId, parsed, report))
				.noneMatch(candidate -> candidate.target().startsWith("menu."));
			verify(automatic.reader(), never()).findMenus(storeId);
			assertRegularReschedule(request);
		}
	}

	private void assertRegularReschedule(SnapshotSubmitRequest request) {
		StoreSyncState state = StoreSyncState.builder().storeId(request.storeId()).source(SyncSource.NAVER)
			.externalId(request.externalId()).tier(SyncTier.T1).build();
		LocalDateTime earlier = request.observedAt().toLocalDateTime().minusDays(1);
		ReflectionTestUtils.setField(state, "menuHash", "existing-naver-menus");
		ReflectionTestUtils.setField(state, "baeminMenuHash", "existing-baemin-menus");
		ReflectionTestUtils.setField(state, "menuObservedAt", earlier);
		ReflectionTestUtils.setField(state, "baeminMenuObservedAt", earlier);
		StoreSyncStateRepository states = mock(StoreSyncStateRepository.class);
		when(states.findForSnapshotUpdate(request.storeId(), SyncSource.NAVER)).thenReturn(Optional.of(state));
		PlaceSnapshotRepository snapshots = mock(PlaceSnapshotRepository.class);
		when(snapshots.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
		ResponseCaptureService captures = mock(ResponseCaptureService.class);
		when(captures.receive(request)).thenReturn(request.observationId());
		when(captures.isLatest(request)).thenReturn(true);
		MenuEvidenceService evidence = mock(MenuEvidenceService.class);
		when(evidence.record(request)).thenReturn(new MenuEvidenceService.Recorded(request.observationId(),
			request.observedAt().toLocalDateTime(), false, false, true));
		when(evidence.isLatest(any(), eq(request))).thenReturn(true);
		ReconcileService reconcile = mock(ReconcileService.class);
		StoreSignalService signals = mock(StoreSignalService.class);
		SnapshotCommandService service = new SnapshotCommandService(snapshots, states, new ContentHashService(parser, mapper),
			parser, reconcile, mapper, mock(PlatformTransactionManager.class), evidence, signals,
			new StoreSignalParser(parser, hoursParser), new RegularHoursTracker(hoursParser, mapper), captures, diagnostics);

		SnapshotSubmitResponse response = service.submit(request);
		assertThat(response.assessment()).isEqualTo("PARTIAL");
		assertThat(state.getNextDueAt()).isAfter(state.getLastSuccessAt());
		assertThat(state.getMenuHash()).isEqualTo("existing-naver-menus");
		assertThat(state.getBaeminMenuHash()).isEqualTo("existing-baemin-menus");
		assertThat(state.getMenuObservedAt()).isEqualTo(earlier);
		assertThat(state.getBaeminMenuObservedAt()).isEqualTo(earlier);
		verify(reconcile).reconcile(eq(request.storeId()), any(), any(), eq(false), eq(false));
		verifyNoInteractions(signals);
	}

	@SuppressWarnings("unchecked")
	private AutomaticHarness automaticHarness(Long storeId, ParsedPlace parsed) {
		ObjectProvider<ServingReader> provider = mock(ObjectProvider.class);
		ServingReader reader = mock(ServingReader.class);
		when(provider.getIfAvailable()).thenReturn(reader);
		when(reader.findStore(storeId)).thenReturn(Optional.of(new StoreCurrentValues(storeId, parsed.name(),
			parsed.roadAddress() != null ? parsed.roadAddress() : parsed.address(), parsed.phone(), "ACTIVE",
			parsed.instagramHandle(), parsed.longitude(), parsed.latitude())));
		when(reader.findMenus(storeId)).thenReturn(List.of(new MenuCurrentValues(999L, "이전 관측 소금빵", 3000,
			null, false, null, null)));
		ProposalCommandService proposals = mock(ProposalCommandService.class);
		Map<Long, ChangeProposal> recorded = new LinkedHashMap<>();
		when(proposals.propose(anyLong(), anyString(), any(), any(), any(), any(), any(), any(), any()))
			.thenAnswer(invocation -> {
				ChangeProposal proposal = ChangeProposal.builder().storeId(invocation.getArgument(0))
					.target(invocation.getArgument(1)).oldValue(invocation.getArgument(2)).newValue(invocation.getArgument(3))
					.source(invocation.getArgument(4, ProvenanceSource.class)).snapshotId(invocation.getArgument(5))
					.producer(invocation.getArgument(6, ProposalProducer.class)).policyVersion(invocation.getArgument(7))
					.reconcileRunId(invocation.getArgument(8, UUID.class)).build();
				Long id = (long)recorded.size() + 1;
				ReflectionTestUtils.setField(proposal, "id", id);
				recorded.put(id, proposal);
				return ChangeProposalResponse.from(proposal);
			});
		MergePolicy mergePolicy = new MergePolicy();
		ReflectionTestUtils.setField(mergePolicy, "mode", ReconcileMode.PROPOSAL_ONLY);
		ReconcileService reconcile = new ReconcileService(provider, proposals, mergePolicy, new BeverageFilter(),
			new MenuCategoryClassifier(), mock(StoreFieldProvenanceRepository.class), mock(StoreSyncStateRepository.class),
			mock(ChangeProposalRepository.class), mock(PlaceSnapshotRepository.class), parser, hoursParser, diagnostics,
			mock(ResponseCaptureService.class), mock(PlatformTransactionManager.class), mapper);
		ReflectionTestUtils.setField(reconcile, "enabled", true);
		return new AutomaticHarness(reconcile, reader, recorded, new AutomaticApplyPolicy(mapper));
	}

	private record AutomaticHarness(ReconcileService service, ServingReader reader,
			Map<Long, ChangeProposal> proposals, AutomaticApplyPolicy policy) {
		List<AutomaticCandidate> reconcile(Long storeId, ParsedPlace parsed, ResponseDiagnostics.Report report) {
			return service.reconcileAutomatic(storeId, null, parsed, report.menuAllowed(), report.baeminAllowed());
		}
		void verify(Long storeId, AutomaticCandidate candidate) {
			policy.verify(proposals.get(candidate.proposalId()), candidate, storeId, Map.of());
		}
	}

	private List<BusinessHourRow> cafeHours() {
		return List.of(new BusinessHourRow("MONDAY", "10:00", "20:00", false),
			new BusinessHourRow("TUESDAY", "10:00", "20:00", false),
			new BusinessHourRow("WEDNESDAY", "10:00", "20:00", false),
			new BusinessHourRow("THURSDAY", "10:00", "20:00", false),
			new BusinessHourRow("FRIDAY", "10:00", "20:00", false),
			new BusinessHourRow("SATURDAY", "10:00", "21:00", false),
			new BusinessHourRow("SUNDAY", "10:00", "21:00", false));
	}

	private SnapshotSubmitRequest request(JsonNode capture) {
		return new SnapshotSubmitRequest(capture.path("storeId").asLong(), SyncSource.NAVER, capture.path("payload"),
			null, capture.path("captureId").asString(), capture.path("externalId").asString(),
			OffsetDateTime.parse(capture.path("observedAt").asString()), 1L);
	}

	private JsonNode capture(long storeId) throws Exception {
		return captures().stream().filter(capture -> capture.path("storeId").asLong() == storeId).findFirst().orElseThrow();
	}

	private List<JsonNode> captures() throws Exception {
		try (InputStream input = getClass().getResourceAsStream("/dataops/observations-20261129.json")) {
			assertThat(input).isNotNull();
			JsonNode fixtures = mapper.readTree(new String(input.readAllBytes(), StandardCharsets.UTF_8));
			List<JsonNode> captures = new ArrayList<>();
			fixtures.forEach(captures::add);
			return captures;
		}
	}

	private JsonNode root(JsonNode payload) {
		return resolve(payload, payload.path("ROOT_QUERY").properties().stream()
			.filter(entry -> entry.getKey().startsWith("placeDetail(")).findFirst().orElseThrow().getValue());
	}

	private JsonNode field(JsonNode object, String name) {
		return object.properties().stream().filter(entry -> entry.getKey().equals(name)
			|| entry.getKey().startsWith(name + "(")).findFirst().orElseThrow().getValue();
	}

	private JsonNode resolve(JsonNode payload, JsonNode node) {
		return node.has("__ref") ? payload.path(node.path("__ref").asString()) : node;
	}
}
