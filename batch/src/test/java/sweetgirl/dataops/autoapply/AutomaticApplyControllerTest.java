package sweetgirl.dataops.autoapply;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import sweetgirl.dataops.config.security.DataopsSecurityConfig;

@WebMvcTest(properties = {"spring.config.name=dataops", "spring.main.web-application-type=servlet", "dataops.auto-apply.enabled=true", "dataops.api-key=test-key"})
@ContextConfiguration(classes = {AutomaticApplyController.class, AutomaticApplyResultQueryService.class, DataopsSecurityConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class, SecurityFilterAutoConfiguration.class})
class AutomaticApplyControllerTest {
	@Autowired private MockMvc mvc;
	@MockitoBean private AutomaticApplyCommandService service;

	@Test void returns_the_existing_response_contract_for_the_exact_capture() throws Exception {
		when(service.apply("capture-1")).thenReturn(new AutomaticApplyResponseDto("capture-1", 2, 1, 1, 0, 0, 0,
			"SOURCE_CONFLICT", List.of(new AutomaticApplyItemResponseDto(7, "HELD", "SOURCE_CONFLICT"))));
		mvc.perform(post("/api/snapshots/capture-1/auto-apply").header("X-Dataops-Key", "test-key"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.captureId").value("capture-1"))
			.andExpect(jsonPath("$.data.applied").value(2)).andExpect(jsonPath("$.data.alreadyApplied").value(1))
			.andExpect(jsonPath("$.data.held").value(1)).andExpect(jsonPath("$.data.failed").value(0))
			.andExpect(jsonPath("$.data.unknown").value(0)).andExpect(jsonPath("$.data.observationHold").value("SOURCE_CONFLICT"))
			.andExpect(jsonPath("$.data.items[0].proposalId").value(7))
			.andExpect(jsonPath("$.data.items[0].status").value("HELD"))
			.andExpect(jsonPath("$.data.items[0].reason").value("SOURCE_CONFLICT"));
		verify(service).apply("capture-1");
	}

	@Test void missing_or_wrong_api_key_never_invokes_the_writer() throws Exception {
		mvc.perform(post("/api/snapshots/capture-1/auto-apply")).andExpect(status().isUnauthorized());
		mvc.perform(post("/api/snapshots/capture-1/auto-apply").header("X-Dataops-Key", "wrong"))
			.andExpect(status().isUnauthorized());
		verifyNoInteractions(service);
	}

	@Test void result_is_missing_when_kafka_is_disabled() throws Exception {
		mvc.perform(get("/api/snapshots/capture-1/auto-apply").header("X-Dataops-Key", "test-key"))
			.andExpect(status().isNotFound());
	}
}

@WebMvcTest(properties = {"spring.config.name=dataops", "dataops.auto-apply.enabled=true", "dataops.kafka.enabled=true", "dataops.api-key=test-key"})
@ContextConfiguration(classes = {AutomaticApplyController.class, AutomaticApplyResultQueryService.class, DataopsSecurityConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class, SecurityFilterAutoConfiguration.class})
class AutomaticApplyKafkaControllerTest {
	private static final String CAPTURE = "capture-1";
	private static final String URL = "/api/snapshots/" + CAPTURE + "/auto-apply";
	@Autowired private MockMvc mvc;
	@MockitoBean private AutomaticApplyCommandService service;
	@MockitoBean private AutomaticApplyOutbox outbox;

	@Test void post_reports_that_the_event_was_queued() throws Exception {
		when(service.enqueue(CAPTURE, outbox)).thenReturn(Optional.empty());
		mvc.perform(post(URL).header("X-Dataops-Key", "test-key"))
			.andExpect(status().isAccepted()).andExpect(jsonPath("$.data.captureId").value(CAPTURE))
			.andExpect(jsonPath("$.data.status").value("QUEUED"));
		verify(service).enqueue(CAPTURE, outbox);
	}

	@Test void get_returns_the_stored_result() throws Exception {
		AutomaticApplyResponseDto result = AutomaticApplyResponseDto.from(CAPTURE, null,
			List.of(new AutomaticApplyItemResponseDto(7, "APPLIED", "VALIDATED")));
		when(outbox.find(CAPTURE)).thenReturn(Optional.of(entry(result)));
		mvc.perform(get(URL).header("X-Dataops-Key", "test-key"))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.captureId").value(CAPTURE))
			.andExpect(jsonPath("$.data.applied").value(1));
	}

	@Test void get_reports_that_the_result_is_pending() throws Exception {
		when(outbox.find(CAPTURE)).thenReturn(Optional.of(entry(null)));
		mvc.perform(get(URL).header("X-Dataops-Key", "test-key"))
			.andExpect(status().isAccepted()).andExpect(jsonPath("$.data.captureId").value(CAPTURE))
			.andExpect(jsonPath("$.data.status").value("QUEUED"));
	}

	@Test void get_returns_not_found_for_an_unknown_capture() throws Exception {
		when(outbox.find(CAPTURE)).thenReturn(Optional.empty());
		mvc.perform(get(URL).header("X-Dataops-Key", "test-key")).andExpect(status().isNotFound());
	}

	@Test void get_requires_the_dataops_key() throws Exception {
		mvc.perform(get(URL)).andExpect(status().isUnauthorized());
		verifyNoInteractions(outbox);
	}

	private AutomaticApplyOutbox.Entry entry(AutomaticApplyResponseDto result) {
		return new AutomaticApplyOutbox.Entry(new AutomaticApplyOutbox.Event(1, UUID.randomUUID(), CAPTURE, 1), Set.of(7L), result);
	}
}

@WebMvcTest(properties = {"spring.config.name=dataops", "spring.main.web-application-type=servlet", "dataops.auto-apply.enabled=false", "dataops.api-key=test-key"})
@ContextConfiguration(classes = {AutomaticApplyController.class, DataopsSecurityConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class, ServletWebSecurityAutoConfiguration.class, SecurityFilterAutoConfiguration.class})
class AutomaticApplyDisabledControllerTest {
	@Autowired private MockMvc mvc;
	@MockitoBean private AutomaticApplyCommandService service;

	@Test void disabled_mode_does_not_register_the_write_endpoint() throws Exception {
		mvc.perform(post("/api/snapshots/capture-1/auto-apply").header("X-Dataops-Key", "test-key"))
			.andExpect(status().isNotFound());
		verifyNoInteractions(service);
	}
}
