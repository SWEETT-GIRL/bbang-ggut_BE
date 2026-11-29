package sweetgirl.dataops.imagesync;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class MenuImagePlanControllerTest {
    @Test void planResponseKeepsCaptureAndHoldEvidence() throws Exception {
        MenuImagePlanService service = mock(MenuImagePlanService.class);
        when(service.plan("capture")).thenReturn(new MenuImagePlanService.Plan("capture",List.of(),
            List.of(new MenuImagePlanService.Hold(10L,"소금빵","IMAGE_NOT_PROVIDED")),null));
        MockMvcBuilders.standaloneSetup(new MenuImagePlanController(service)).build()
            .perform(post("/api/snapshots/capture/image-plan"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.data.captureId").value("capture"))
            .andExpect(jsonPath("$.data.holds[0].reason").value("IMAGE_NOT_PROVIDED"));
    }
}
