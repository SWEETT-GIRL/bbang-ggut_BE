package sweetgirl.dataops.refresh;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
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

@WebMvcTest(properties={"spring.config.name=dataops","spring.main.web-application-type=servlet","dataops.auto-apply.enabled=true","dataops.api-key=test-key"})
@ContextConfiguration(classes={RefreshRecoveryController.class,DataopsSecurityConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class,ServletWebSecurityAutoConfiguration.class,SecurityFilterAutoConfiguration.class})
class RefreshRecoveryControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private RefreshRecoveryCommandService service;
    private final UUID run=UUID.randomUUID(), capture=UUID.randomUUID();
    private String path() { return "/api/refresh-runs/"+run+"/items/1/renew-expired"; }
    private String body(long attempt) { return "{\"captureId\":\""+capture+"\",\"attemptSeq\":"+attempt+",\"receipt\":{}}"; }
    @Test void returns_committed_replacement_identity() throws Exception {
        UUID replacement=UUID.randomUUID();
        when(service.renew(eq(run),eq(1),any())).thenReturn(new RefreshRecoveryCommandService.Result(capture,replacement,2,true));
        mvc.perform(post(path()).header("X-Dataops-Key","test-key").contentType("application/json").content(body(1)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.previousCaptureId").value(capture.toString()))
            .andExpect(jsonPath("$.data.captureId").value(replacement.toString())).andExpect(jsonPath("$.data.attemptSeq").value(2))
            .andExpect(jsonPath("$.data.replayed").value(true));
    }
    @Test void missing_or_wrong_key_never_calls_recovery() throws Exception {
        mvc.perform(post(path()).contentType("application/json").content(body(1))).andExpect(status().isUnauthorized());
        mvc.perform(post(path()).header("X-Dataops-Key","wrong").contentType("application/json").content(body(1)))
            .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void invalid_generation_and_capture_are_rejected_before_service() throws Exception {
        mvc.perform(post(path()).header("X-Dataops-Key","test-key").contentType("application/json").content(body(0)))
            .andExpect(status().isBadRequest());
        mvc.perform(post(path()).header("X-Dataops-Key","test-key").contentType("application/json")
            .content("{\"captureId\":null,\"attemptSeq\":1,\"receipt\":{}}"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}

@WebMvcTest(properties={"spring.config.name=dataops","spring.main.web-application-type=servlet","dataops.auto-apply.enabled=false","dataops.api-key=test-key"})
@ContextConfiguration(classes={RefreshRecoveryController.class,DataopsSecurityConfig.class})
@ImportAutoConfiguration({SecurityAutoConfiguration.class,ServletWebSecurityAutoConfiguration.class,SecurityFilterAutoConfiguration.class})
class RefreshRecoveryDisabledControllerTest {
    @Autowired private MockMvc mvc;
    @MockitoBean private RefreshRecoveryCommandService service;
    @Test void disabled_auto_apply_does_not_expose_recovery() throws Exception {
        mvc.perform(post("/api/refresh-runs/"+UUID.randomUUID()+"/items/1/renew-expired").header("X-Dataops-Key","test-key"))
            .andExpect(status().isNotFound());
        verifyNoInteractions(service);
    }
}
