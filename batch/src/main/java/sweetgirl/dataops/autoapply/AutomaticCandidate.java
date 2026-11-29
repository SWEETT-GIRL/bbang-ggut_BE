package sweetgirl.dataops.autoapply;

import sweetgirl.dataops.menureview.MenuAdmissionWorkflow.Decision;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;

/** Values judged from this capture, rather than whatever happens to be PENDING later. */
public record AutomaticCandidate(long proposalId, String target, String oldValue, String newValue,
		ProvenanceSource source, Decision menuAdmission) {
	public AutomaticCandidate(long proposalId, String target, String oldValue, String newValue, ProvenanceSource source) {
		this(proposalId, target, oldValue, newValue, source, null);
	}

	AutomaticCandidate withMenuAdmission(Decision admission) {
		return new AutomaticCandidate(proposalId, target, oldValue, newValue, source, admission);
	}
}
