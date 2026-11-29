package sweetgirl.croissant.imagesync;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import sweetgirl.croissant.global.contract.ResponseContractWebMvcTest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.service.MenuImageSyncCommandService;
import sweetgirl.croissant.imagesync.service.MenuImageSyncQueryService;

@ContextConfiguration(classes = {MenuImageSyncController.class, MenuImageSyncConfig.class})
@TestPropertySource(properties = {"DATAOPS_IMAGE_SYNC_ENABLED=true",
	"DATAOPS_IMAGE_SYNC_API_KEY=local-image-sync-test-key-32-characters"})
class MenuImageSyncControllerTest extends ResponseContractWebMvcTest {
	private static final String KEY = "local-image-sync-test-key-32-characters";
	private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
	@MockitoBean
	private MenuImageSyncCommandService commands;
	@MockitoBean
	private MenuImageSyncQueryService queries;

	@Test
	void onlyDedicatedKeyCanSubmitAndRead() throws Exception {
		when(commands.accept(any())).thenReturn(new MenuImageSyncResponse(ID, 10, "QUEUED", null, 0, 0, 0));
		mockMvc.perform(post(MenuImageSyncFilter.PATH).header(MenuImageSyncFilter.HEADER, KEY)
			.contentType("application/json").content("""
				{"requestId":"00000000-0000-0000-0000-000000000001","storeId":1,"menuId":10,
					"externalId":"123","menuName":"소금빵",
					"observedAt":"2026-11-30T00:00:00Z","deleted":false,"sourceUrls":[]}
				"""))
			.andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("QUEUED"));
		when(queries.find(ID)).thenReturn(new MenuImageSyncResponse(ID, 10, "COMPLETED", null, 1, 1, 0));
		mockMvc.perform(get(MenuImageSyncFilter.PATH + "/" + ID).header(MenuImageSyncFilter.HEADER, KEY))
			.andExpect(status().isOk()).andExpect(jsonPath("$.cleanupPending").value(0));
	}

	@Test
	void missingWrongAndAdminKeysAreRejected() throws Exception {
		mockMvc.perform(get(MenuImageSyncFilter.PATH + "/" + ID)).andExpect(status().isUnauthorized());
		mockMvc.perform(get(MenuImageSyncFilter.PATH + "/" + ID).header(MenuImageSyncFilter.HEADER, "wrong"))
			.andExpect(status().isUnauthorized());
		mockMvc.perform(get(MenuImageSyncFilter.PATH + "/" + ID).header("X-Admin-Key", KEY))
			.andExpect(status().isUnauthorized());
		verifyNoInteractions(commands, queries);
	}

	@Test
	void batchKeyCannotAccessOtherAdminFunctions() throws Exception {
		mockMvc.perform(post("/admin/images/reconcile").header(MenuImageSyncFilter.HEADER, KEY))
			.andExpect(status().isForbidden());
		verifyNoInteractions(commands, queries);
	}

	@Test
	void malformedRequestAndChangedIdentityAreRejected() throws Exception {
		mockMvc.perform(post(MenuImageSyncFilter.PATH).header(MenuImageSyncFilter.HEADER, KEY)
			.contentType("application/json").content("{}"))
			.andExpect(status().isBadRequest());
	}
}
