package sweetgirl.dataops.autoapply;

import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import sweetgirl.dataops.proposal.entity.ChangeProposal;
import sweetgirl.dataops.proposal.enums.ProposalStatus;
import sweetgirl.dataops.proposal.repository.ChangeProposalRepository;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.snapshot.service.ResponseDigests;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnProperty(name = "dataops.auto-apply.enabled", havingValue = "true")
public class MenuUpdateExclusionCommandService {
    private final JdbcTemplate jdbc;
    private final ChangeProposalRepository proposals;
    private final AutomaticApplyQueryService queries;
    private final MenuPriceUpdateSourceQueryService menuSources;
    private final AutomaticApplyPolicy policy;
    private final ObjectMapper mapper;

    public MenuUpdateExclusionCommandService(DataSource source, ChangeProposalRepository proposals,
            AutomaticApplyQueryService queries, MenuPriceUpdateSourceQueryService menuSources,
            AutomaticApplyPolicy policy, ObjectMapper mapper) {
        this.jdbc = new JdbcTemplate(source);
        this.proposals = proposals;
        this.queries = queries;
        this.menuSources = menuSources;
        this.policy = policy;
        this.mapper = mapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<AutomaticApplyItemResponseDto> exclude(AutomaticApplyQueryService.CaptureResponseDto capture,
            AutomaticCandidate candidate, String version, StoreObservationBarrier.ApprovalScope scope,
            Runnable verifyCapture) {
        if (candidate.source() != sweetgirl.dataops.reconcile.enums.ProvenanceSource.BAEMIN
                || !candidate.target().matches("menu\\.\\d+\\.(price|description)")) return Optional.empty();
        scope.assertHeld();
        ChangeProposal proposal = proposals.findForApplyUpdate(candidate.proposalId())
            .orElseThrow(() -> new AutomaticApplyException.Hold(AutomaticApplyException.Reason.PROPOSAL_MISSING));
        verifyCapture.run();
        if (proposal.getStatus() != ProposalStatus.PENDING)
            return Optional.of(AutomaticApplyItemResponseDto.from(AutomaticApplyQueryService.ProposalStateResponseDto.from(proposal)));
        Optional<MenuUpdateEvidencePolicy.ExclusionEvidence> decision = menuSources.findExclusion(capture, candidate);
        if (decision.isEmpty()) return Optional.empty();
        if (proposals.requiresAgentManifest(candidate.proposalId()) || proposals.hasUnresolvedTarget(candidate.proposalId()))
            throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.AGENT_APPROVAL_REQUIRED);
        policy.verifyExclusion(proposal, candidate, capture.request().storeId(), queries.findSources(capture.request().storeId()));
        MenuUpdateEvidencePolicy.ExclusionEvidence evidence = decision.get();
        jdbc.update("""
            INSERT INTO menu_update_exclusion(proposal_id,capture_id,policy_version,payload_sha256,reason,evidence)
            VALUES(?,?,?,?,?,CAST(? AS jsonb))
            """, candidate.proposalId(), capture.request().observationId(), version,
            ResponseDigests.sha256(mapper.writeValueAsString(capture.request().payload())), evidence.reason(), mapper.writeValueAsString(evidence));
        int updated = jdbc.update("""
            UPDATE change_proposal SET status='EXCLUDED', apply_outcome_reason=?,
                review_note='관측 원본과 정책으로 갱신 비대상 판정. menu_update_exclusion 근거 참조.',
                reviewed_at=now(), updated_at=now() WHERE id=? AND status='PENDING'
            """, evidence.reason(), candidate.proposalId());
        if (updated != 1) throw new AutomaticApplyException.Hold(AutomaticApplyException.Reason.CANDIDATE_CONFLICT);
        return Optional.of(new AutomaticApplyItemResponseDto(candidate.proposalId(), "EXCLUDED", evidence.reason()));
    }
}
