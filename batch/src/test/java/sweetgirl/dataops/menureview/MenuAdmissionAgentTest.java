package sweetgirl.dataops.menureview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import sweetgirl.croissant.external.llm.LlmProvider;
import sweetgirl.croissant.external.llm.client.LlmClientRegistry;
import sweetgirl.croissant.external.llm.dto.LlmModelRef;
import sweetgirl.croissant.external.llm.dto.LlmRequest;
import sweetgirl.croissant.external.llm.dto.LlmResult;
import sweetgirl.croissant.external.llm.exception.LlmErrorCode;
import sweetgirl.croissant.external.llm.exception.LlmException;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Answer;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Evidence;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Field;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Reason;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Result;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Status;
import sweetgirl.dataops.menureview.MenuAdmissionAgent.Verdict;
import sweetgirl.dataops.menureview.MenuAdmissionEvaluationMain.Metrics;
import sweetgirl.dataops.menureview.MenuAdmissionEvaluationMain.Report;
import sweetgirl.dataops.menureview.MenuAdmissionEvaluationMain.Sample;
import tools.jackson.databind.ObjectMapper;

class MenuAdmissionAgentTest {
	private final LlmClientRegistry clients = mock(LlmClientRegistry.class);
	private final MenuAdmissionAgent agent = new MenuAdmissionAgent(clients,
		new LlmModelRef(LlmProvider.GEMINI, "fixture-model"), new ObjectMapper());

	@Test
	void keeps_a_valid_decision_and_an_exact_piece_of_evidence() {
		answer(new Answer(Verdict.ADMIT, Reason.BAKERY_PRODUCT, Field.NAME, "버터바"));
		Result result = agent.judge(new Evidence("버터바 말차", null, null));
		assertThat(result.verdict()).isEqualTo(Verdict.ADMIT);
		assertThat(result.status()).isEqualTo(Status.VALID);
		assertThat(result.quote()).isEqualTo("버터바");

		ArgumentCaptor<LlmRequest> request = ArgumentCaptor.forClass(LlmRequest.class);
		verify(clients).generateStructured(request.capture(), eq(Answer.class));
		assertThat(request.getValue().prompt()).endsWith("{\"NAME\":\"버터바 말차\"}");
	}

	@Test
	void holds_a_bakery_name_in_a_beverage_group_even_when_the_model_cites_the_group_correctly() {
		answer(new Answer(Verdict.EXCLUDE, Reason.BEVERAGE, Field.GROUP, "음료"));
		Result result = agent.judge(new Evidence("버터바 말차", "음료", "시그니처 말차"));
		assertThat(result.verdict()).isEqualTo(Verdict.HOLD);
		assertThat(result.status()).isEqualTo(Status.EVIDENCE_CONFLICT);
	}

	@Test
	void holds_a_beverage_name_in_a_bakery_group_but_accepts_a_nonconflicting_group() {
		answer(new Answer(Verdict.EXCLUDE, Reason.BEVERAGE, Field.NAME, "아메리카노"));
		assertThat(agent.judge(new Evidence("아메리카노", "빵", null)).status()).isEqualTo(Status.EVIDENCE_CONFLICT);
		Result result = agent.judge(new Evidence("아메리카노", "대표메뉴", null));
		assertThat(result.verdict()).isEqualTo(Verdict.EXCLUDE);
		assertThat(result.status()).isEqualTo(Status.VALID);
	}

	@Test
	void holds_a_made_up_quote_or_a_reason_that_does_not_match_the_verdict() {
		Evidence drink = new Evidence("라때핫", null, null);
		answer(new Answer(Verdict.ADMIT, Reason.BAKERY_PRODUCT, Field.DESCRIPTION, "식빵"));
		assertThat(agent.judge(drink).status()).isEqualTo(Status.INVALID_RESPONSE);

		answer(new Answer(Verdict.ADMIT, Reason.BEVERAGE, Field.NAME, "라때"));
		Result invalid = agent.judge(drink);
		assertThat(invalid.status()).isEqualTo(Status.INVALID_RESPONSE);
		assertThat(invalid.verdict()).isEqualTo(Verdict.HOLD);
	}

	@Test
	void holds_a_provider_failure_and_records_it_separately_from_a_business_hold() {
		when(clients.generateStructured(any(LlmRequest.class), eq(Answer.class)))
			.thenThrow(new LlmException(LlmErrorCode.RATE_LIMITED));
		Result result = agent.judge(new Evidence("시그니처", null, null));
		assertThat(result.verdict()).isEqualTo(Verdict.HOLD);
		assertThat(result.status()).isEqualTo(Status.MODEL_ERROR);
		assertThat(result.errorCode()).isEqualTo("RATE_LIMITED");
	}

	@Test
	void evaluates_the_existing_rules_and_counts_model_holds_as_separate_from_exclusion() {
		Sample[] samples = {
			new Sample("butterbar", new Evidence("버터바 말차", null, null), Verdict.ADMIT),
			new Sample("poke", new Evidence("베이글 연어 포케", null, null), Verdict.EXCLUDE),
		};
		Report report = MenuAdmissionEvaluationMain.evaluate(samples, "fixture-hash", null, null);
		assertThat(report.rules()).isEqualTo(new Metrics(2, 2, 0, 0, 0, 0, 0));
		assertThat(report.agent()).isNull();
		assertThat(Metrics.count(List.of(Verdict.ADMIT, Verdict.HOLD, Verdict.EXCLUDE),
			List.of(Verdict.HOLD, Verdict.ADMIT, Verdict.EXCLUDE))).isEqualTo(new Metrics(3, 1, 1, 0, 0, 1, 1));
		assertThat(Metrics.count(List.of(Verdict.ADMIT, Verdict.HOLD), List.of(Verdict.EXCLUDE, Verdict.EXCLUDE)))
			.isEqualTo(new Metrics(2, 0, 0, 1, 1, 0, 0));
	}

	private void answer(Answer expected) {
		when(clients.generateStructured(any(LlmRequest.class), eq(Answer.class)))
			.thenReturn(new LlmResult<>(expected, LlmProvider.GEMINI, "fixture-model", 12, 30, 10, 0, null));
	}
}
