package sweetgirl.dataops.autoapply;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import sweetgirl.dataops.snapshot.service.ResponseDigests;
import sweetgirl.dataops.serving.client.ServingWriter;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MenuPriceRevision;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.policy.MergePolicy;
import sweetgirl.dataops.reconcile.policy.BeverageFilter;
import sweetgirl.dataops.reconcile.policy.MenuProductTerms;
import sweetgirl.dataops.reconcile.policy.MenuCategoryClassifier;

import sweetgirl.dataops.agentapply.AgentApplyHold;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;
import sweetgirl.dataops.menureview.MenuAdmissionBatchGate;
import sweetgirl.dataops.menureview.MenuAdmissionBatchGate.Key;
import sweetgirl.dataops.menureview.MenuAdmissionWorkflow.Decision;
import sweetgirl.dataops.snapshot.parser.ParsedPlace;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService.CaptureResponseDto;
import sweetgirl.dataops.autoapply.AutomaticApplyQueryService.PlanResponseDto;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.proposal.exception.ProposalException;
import sweetgirl.dataops.proposal.service.ProposalCommandService;
import sweetgirl.dataops.reconcile.service.ReconcileService;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.snapshot.parser.NaverPlaceParser;
import sweetgirl.dataops.snapshot.service.ResponseDiagnostics;
import sweetgirl.dataops.sync.enums.SyncSource;
import tools.jackson.databind.ObjectMapper;

/** Prepare/commit first, then claim and apply. No serving write runs in the snapshot transaction. */
@Service
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ConditionalOnProperty(name = "dataops.auto-apply.enabled", havingValue = "true")
public class AutomaticApplyCommandService {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transaction;
	private final ObjectMapper mapper;
	private final StoreObservationBarrier barrier;
	private final ResponseDiagnostics diagnostics;
	private final NaverPlaceParser parser;
	private final ReconcileService reconcile;
	private final AutomaticApplyQueryService queries;
	private final AutomaticApplyPolicy policy;
	private final ProposalCommandService commands;
	private final AutomaticApplyWriter writer;
	private final MenuPriceUpdateSourceQueryService menuSourceGate;
	private final String policyVersion;
	private final MenuUpdateExclusionCommandService exclusions;
	private final Optional<MenuAdmissionBatchGate> menuAdmission;

	public AutomaticApplyCommandService(DataSource dataSource, PlatformTransactionManager transactionManager,
			ObjectMapper mapper, StoreObservationBarrier barrier, ResponseDiagnostics diagnostics, NaverPlaceParser parser,
			ReconcileService reconcile, AutomaticApplyQueryService queries,
			AutomaticApplyPolicy policy, ProposalCommandService commands, AutomaticApplyWriter writer,
			MenuPriceUpdateSourceQueryService menuSourceGate, MenuUpdateExclusionCommandService exclusions,
			Optional<MenuAdmissionBatchGate> menuAdmission) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.transaction = new TransactionTemplate(transactionManager);
		this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.mapper = mapper;
		this.barrier = barrier;
		this.diagnostics = diagnostics;
		this.parser = parser;
		this.reconcile = reconcile;
		this.queries = queries;
		this.policy = policy;
		this.commands = commands;
		this.writer = writer;
		this.menuSourceGate = menuSourceGate;
		this.exclusions = exclusions;
		this.menuAdmission = menuAdmission;
		this.policyVersion = AutomaticApplyPolicy.VERSION + ":" + ResponseDigests.sha256(
			diagnostics.runtimeParserDigest() + MenuProductTerms.definition()
				+ menuAdmission.map(MenuAdmissionBatchGate::version).orElse("") + ResponseDigests.classes(
				AutomaticApplyPolicy.class, ReconcileService.class, ProposalCommandService.class,
				ServingWriter.class, ServingReader.class, ServingReader.MenuUpdateState.class, MenuPriceRevision.class,
				MergePolicy.class,
				BeverageFilter.class,
				MenuCategoryClassifier.class,
				MenuPriceUpdateSourceQueryService.class, MenuUpdateEvidencePolicy.class, MenuUpdateExclusionCommandService.class,
				MenuUpdateEvidencePolicy.MenuOccurrence.class, MenuUpdateEvidencePolicy.ExclusionEvidence.class, MenuUpdateEvidencePolicy.MenuEvidence.class, MenuCompositionPolicy.class, MenuProductTerms.class,
				MenuPriceUpdateSourceQueryService.Verification.class, ProposalCommandService.AutomaticApproval.class,
				AutomaticApplyCommandService.class, AutomaticApplyQueryService.class, CaptureResponseDto.class,
				MenuAdmissionBatchGate.class,
				sweetgirl.dataops.menureview.MenuAdmissionAgent.class,
				sweetgirl.dataops.menureview.MenuAdmissionWorkflow.class,
				sweetgirl.dataops.menureview.MenuAdmissionModels.class));
	}

	public String currentPolicyVersion() { return policyVersion; }

	public AutomaticApplyResponseDto apply(String captureId) {
		CaptureResponseDto initial = queries.findCapture(captureId);
		long storeId = initial.request().storeId();
		Preparation prepared;
		try {
			prepared = assessMenuAdmission(initial);
		} catch (AutomaticApplyException.Hold held) {
			return AutomaticApplyResponseDto.from(captureId, held.getMessage(), List.of());
		}
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(storeId)) {
			CaptureResponseDto capture = queries.findCapture(captureId);
			PlanResponseDto plan;
			try {
				plan = loadPlan(capture, prepared);
			} catch (AutomaticApplyException.Hold held) {
				return AutomaticApplyResponseDto.from(captureId, held.getMessage(), List.of());
			}
			return applyPlan(capture, plan, scope);
		}
	}

	public Optional<AutomaticApplyResponseDto> enqueue(String captureId, AutomaticApplyOutbox outbox) {
		Optional<AutomaticApplyOutbox.Entry> prior = outbox.find(captureId);
		if (prior.isPresent()) return prior.map(AutomaticApplyOutbox.Entry::result);
		CaptureResponseDto initial = queries.findCapture(captureId);
		long storeId = initial.request().storeId();
		Preparation prepared;
		try {
			prepared = assessMenuAdmission(initial);
		} catch (AutomaticApplyException.Hold held) {
			return Optional.of(AutomaticApplyResponseDto.from(captureId, held.getMessage(), List.of()));
		}
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(storeId)) {
			Optional<AutomaticApplyOutbox.Entry> existing = outbox.find(captureId);
			if (existing.isPresent()) return existing.map(AutomaticApplyOutbox.Entry::result);
			CaptureResponseDto capture = queries.findCapture(captureId);
			PlanResponseDto plan;
			try {
				plan = loadPlan(capture, prepared);
			} catch (AutomaticApplyException.Hold held) {
				return Optional.of(AutomaticApplyResponseDto.from(captureId, held.getMessage(), List.of()));
			}
			List<Long> approved = new ArrayList<>();
			List<AutomaticApplyItemResponseDto> settled = new ArrayList<>();
			for (AutomaticCandidate candidate : plan.candidates()) {
				AutomaticApplyItemResponseDto outcome = savedOutcome(plan, candidate)
					.orElseGet(() -> decide(capture, plan, candidate, scope, true));
				if ("APPROVED_FOR_DISPATCH".equals(outcome.status())) approved.add(candidate.proposalId());
				else settled.add(outcome);
			}
			AutomaticApplyResponseDto result = approved.isEmpty() ? AutomaticApplyResponseDto.from(captureId, null, settled) : null;
			transaction.executeWithoutResult(status -> {
				scope.assertHeld();
				settled.stream().filter(outcome -> !plan.results().has(Long.toString(outcome.proposalId())))
					.forEach(outcome -> saveOutcome(captureId, outcome));
				outbox.save(captureId, storeId, approved, result);
			});
			return Optional.ofNullable(result);
		}
	}

	public boolean consume(AutomaticApplyOutbox.Event event, AutomaticApplyOutbox outbox) {
		AutomaticApplyOutbox.Entry found = requireEvent(event, outbox);
		if (found.result() != null) return false;
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(event.storeId())) {
			AutomaticApplyOutbox.Entry entry = requireEvent(event, outbox);
			if (entry.result() != null) return false;
			CaptureResponseDto capture = queries.findCapture(event.captureId());
			if (capture.request().storeId() != event.storeId()) throw new IllegalStateException("Outbox store mismatch");
			PlanResponseDto plan = queries.findPlan(event.captureId()).orElseThrow();
			requireApprovedCandidates(plan, entry.approved());
			AutomaticApplyResponseDto result = applyPlan(capture, plan, scope);
			scope.assertHeld();
			outbox.complete(event, result);
			return true;
		}
	}

	private AutomaticApplyOutbox.Entry requireEvent(AutomaticApplyOutbox.Event event, AutomaticApplyOutbox outbox) {
		return outbox.find(event.captureId()).filter(entry -> entry.event().equals(event) && !entry.approved().isEmpty())
			.orElseThrow(() -> new IllegalArgumentException("Event does not match durable approval"));
	}

	private void requireApprovedCandidates(PlanResponseDto plan, Set<Long> approved) {
		for (AutomaticCandidate candidate : plan.candidates()) {
			if (!plan.results().has(Long.toString(candidate.proposalId())) && !approved.contains(candidate.proposalId()))
				throw new IllegalStateException("Candidate lacks durable Kafka approval: " + candidate.proposalId());
		}
	}

	private PlanResponseDto loadPlan(CaptureResponseDto capture, Preparation prepared) {
		return queries.findPlan(capture.request().observationId()).orElseGet(() -> {
			verifyCapture(capture);
			if (prepared != null && !Objects.equals(prepared.payloadDigest(), capture.payloadDigest())) {
				throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.STALE_OBSERVATION);
			}
			return Objects.requireNonNull(transaction.execute(status -> prepare(capture, prepared)));
		});
	}

	private AutomaticApplyResponseDto applyPlan(CaptureResponseDto capture, PlanResponseDto plan,
			StoreObservationBarrier.ApprovalScope scope) {
		String captureId = capture.request().observationId();
		List<AutomaticApplyItemResponseDto> items = new ArrayList<>();
		for (AutomaticCandidate candidate : plan.candidates()) {
			items.add(savedOutcome(plan, candidate).orElseGet(() -> {
				var outcome = decide(capture, plan, candidate, scope, false);
				saveOutcome(captureId, outcome);
				return outcome;
			}));
		}
		return AutomaticApplyResponseDto.from(captureId, null, items);
	}

	private Optional<AutomaticApplyItemResponseDto> savedOutcome(PlanResponseDto plan, AutomaticCandidate candidate) {
		var value = plan.results().get(Long.toString(candidate.proposalId()));
		if (value == null) return Optional.empty();
		var saved = mapper.treeToValue(value, AutomaticApplyItemResponseDto.class);
		if ("EXCLUDED".equals(saved.status()) && !policyVersion.equals(plan.version()))
			return Optional.of(new AutomaticApplyItemResponseDto(candidate.proposalId(), "HELD", "POLICY_CHANGED"));
		return Optional.of(saved.replayed());
	}

	private void saveOutcome(String captureId, AutomaticApplyItemResponseDto outcome) {
		jdbc.update("""
			UPDATE response_auto_apply SET results = results || jsonb_build_object(CAST(? AS text), CAST(? AS jsonb)),
			updated_at = now() WHERE capture_id = ?
			""", Long.toString(outcome.proposalId()), mapper.writeValueAsString(outcome), captureId);
	}

	private AutomaticApplyItemResponseDto decide(CaptureResponseDto capture, PlanResponseDto plan,
			AutomaticCandidate candidate, StoreObservationBarrier.ApprovalScope scope, boolean dispatchOnly) {
		try {
			if (!policyVersion.equals(plan.version())) throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.POLICY_CHANGED);
			verifyCapture(capture);
			var proposal = queries.findProposal(candidate.proposalId());
			if (proposal.status() != ProposalStatus.PENDING) return AutomaticApplyItemResponseDto.from(proposal);
			if (menuAdmission.isPresent() && candidate.target().startsWith("menu.add.")) {
				Decision admission = candidate.menuAdmission();
				if (admission == null) return new AutomaticApplyItemResponseDto(candidate.proposalId(), "HELD", "MENU_ADMISSION_NOT_EVALUATED");
				if (admission.verdict() != Verdict.ADMIT) {
					String status = admission.verdict() == Verdict.EXCLUDE ? "EXCLUDED" : "HELD";
					return new AutomaticApplyItemResponseDto(candidate.proposalId(), status, admission.reason());
				}
			}
			java.util.Optional<AutomaticApplyItemResponseDto> excluded = exclusions.exclude(capture, candidate, policyVersion, scope, () -> verifyCapture(capture));
			if (excluded.isPresent()) return excluded.get();
			MenuPriceUpdateSourceQueryService.Verification menuVerification = menuSourceGate.verify(capture, candidate,
				queries.findSources(capture.request().storeId()));
			var approval = new ProposalCommandService.AutomaticApproval(capture.request().externalId(), locked -> {
					verifyCapture(capture);
					Map<String, ProvenanceSource> sources =
						queries.findSources(capture.request().storeId());
					MenuPriceUpdateSourceQueryService.Verification rechecked = menuSourceGate.verify(capture, candidate, sources);
					if (!menuVerification.equals(rechecked)) throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
					policy.verify(locked, candidate, capture.request().storeId(), sources, rechecked.registeredPriceBaseline());
				}, menuVerification.revision());
			if (dispatchOnly) {
				commands.verifyAutomaticDispatch(candidate.proposalId(), writer.writer(), scope, approval);
				return new AutomaticApplyItemResponseDto(candidate.proposalId(), "APPROVED_FOR_DISPATCH", "VALIDATED");
			}
			commands.approveAutomatically(candidate.proposalId(), writer.writer(), scope, approval);
			return new AutomaticApplyItemResponseDto(candidate.proposalId(), "APPLIED", "VALIDATED");
		} catch (AutomaticApplyException.Hold | AgentApplyHold held) {
			return new AutomaticApplyItemResponseDto(candidate.proposalId(), "HELD", held.getMessage());
		} catch (ProposalException failure) {
			var current = queries.findProposal(candidate.proposalId());
			return current.status() == ProposalStatus.PENDING
				? new AutomaticApplyItemResponseDto(candidate.proposalId(), "HELD", failure.getErrorCode().toString())
				: AutomaticApplyItemResponseDto.from(current);
		}
	}

	private Preparation assessMenuAdmission(CaptureResponseDto capture) {
		if (menuAdmission.isEmpty() || queries.findPlan(capture.request().observationId()).isPresent()) return null;
		verifyCapture(capture);
		Preparation parsed = parse(capture);
		Map<Key, Decision> decisions = reconcile.assessNewMenus(capture.request().storeId(), parsed.parsed(),
			parsed.menuAllowed(), parsed.baeminAllowed(), menuAdmission.orElseThrow());
		return new Preparation(parsed.payloadDigest(), parsed.parsed(), parsed.menuAllowed(), parsed.baeminAllowed(), decisions);
	}

	private Preparation parse(CaptureResponseDto capture) {
		ResponseDiagnostics.Report report = diagnostics.inspect(capture.request());
		if (report.held() || !report.targetVerified()) {
			throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.STRUCTURE_CHANGED);
		}
		ParsedPlace parsed = ResponseDiagnostics.parsePreservingInput(parser, capture.request().payload());
		return new Preparation(capture.payloadDigest(), parsed, report.menuAllowed(), report.baeminAllowed(), Map.of());
	}

	private PlanResponseDto prepare(CaptureResponseDto capture, Preparation assessed) {
		Preparation prepared = assessed == null ? parse(capture) : assessed;
		Long snapshotId = capture.receipt().path("snapshotId").isNumber() ? capture.receipt().path("snapshotId").asLong() : null;
		List<AutomaticCandidate> candidates = reconcile.reconcileAutomatic(capture.request().storeId(), snapshotId,
			prepared.parsed(), prepared.menuAllowed(), prepared.baeminAllowed());
		if (assessed != null) {
			candidates = candidates.stream().map(candidate -> candidate.target().startsWith("menu.add.")
				? candidate.withMenuAdmission(prepared.decisions().get(new Key(candidate.source(), candidate.newValue())))
				: candidate).toList();
		}
		jdbc.update("INSERT INTO response_auto_apply (capture_id, policy_version, candidates) VALUES (?, ?, CAST(? AS jsonb))",
			capture.request().observationId(), policyVersion, mapper.writeValueAsString(candidates));
		return new PlanResponseDto(policyVersion, candidates, mapper.createObjectNode());
	}

	private record Preparation(String payloadDigest, ParsedPlace parsed, boolean menuAllowed, boolean baeminAllowed,
			Map<Key, Decision> decisions) {}

	private void verifyCapture(CaptureResponseDto capture) {
		if (!capture.verified() || capture.request().source() != SyncSource.NAVER || capture.request().observedAt() == null
			|| capture.receipt().isNull() || "HELD".equals(capture.status())
			|| !List.of("READY", "PARTIAL").contains(capture.receipt().path("assessment").asString("")))
			throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.OBSERVATION_HELD);
		if (capture.request().observedAt().isBefore(OffsetDateTime.now().minusHours(6)))
			throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.OBSERVATION_EXPIRED);
		// Even a newer RECEIVED/unverified raw is a barrier; it may reveal a changed structure.
		if (!queries.isLatestCapture(capture.request().observationId())) throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.STALE_OBSERVATION);
	}
}
