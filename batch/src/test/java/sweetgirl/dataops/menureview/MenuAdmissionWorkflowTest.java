package sweetgirl.dataops.menureview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import sweetgirl.dataops.menureview.MenuAdmissionAgent.Answer;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Field;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Reason;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;
import sweetgirl.dataops.menureview.MenuAdmissionModels.Citation;

class MenuAdmissionWorkflowTest {
	private final MenuAdmissionModels models = mock(MenuAdmissionModels.class);
	private final MenuAdmissionWorkflow workflow = new MenuAdmissionWorkflow(models);
	private final Evidence original = new Evidence("라때 핫", null, null);
	private final Evidence alternative = new Evidence("라때 핫", "음료", "따뜻한 커피");

	@Test
	void uses_claude_when_jev_holds_and_the_verified_alternative_adds_evidence() {
		when(models.classify(eq(original), any())).thenReturn(Verdict.HOLD);
		when(models.rejudge(eq(original), eq(alternative), any()))
			.thenReturn(new Citation("ALTERNATIVE", new Answer(Verdict.EXCLUDE, Reason.BEVERAGE, Field.DESCRIPTION, "커피")));

		assertThat(workflow.judge(original, alternative).verdict()).isEqualTo(Verdict.EXCLUDE);
		verify(models).rejudge(eq(original), eq(alternative), any());
	}

	@Test
	void skips_claude_when_the_alternative_repeats_the_same_fields() {
		when(models.classify(eq(original), any())).thenReturn(Verdict.HOLD);

		assertThat(workflow.judge(original, original).reason()).isEqualTo("MENU_ADMISSION_EVIDENCE_MISSING");
		verify(models).classify(eq(original), any());
		verifyNoMoreInteractions(models);
	}

	@Test
	void holds_when_claude_attributes_a_quote_to_the_wrong_source() {
		when(models.classify(eq(original), any())).thenReturn(Verdict.HOLD);
		when(models.rejudge(eq(original), eq(alternative), any()))
			.thenReturn(new Citation("ORIGINAL", new Answer(Verdict.EXCLUDE, Reason.BEVERAGE, Field.DESCRIPTION, "커피")));

		assertThat(workflow.judge(original, alternative).reason()).isEqualTo("MENU_ADMISSION_INVALID_EVIDENCE");
	}
}
