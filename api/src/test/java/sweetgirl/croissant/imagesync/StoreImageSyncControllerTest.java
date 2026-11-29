package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import sweetgirl.croissant.global.contract.ResponseContractWebMvcTest;
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncTarget;
import sweetgirl.croissant.imagesync.service.ImageSyncCommandService;
import sweetgirl.croissant.imagesync.service.ImageSyncQueryService;

@ContextConfiguration(classes = {StoreImageSyncController.class, MenuImageSyncConfig.class})
@TestPropertySource(properties = {"DATAOPS_IMAGE_SYNC_ENABLED=true",
	"DATAOPS_IMAGE_SYNC_API_KEY=local-image-sync-test-key-32-characters"})
class StoreImageSyncControllerTest extends ResponseContractWebMvcTest {
	private static final String KEY = "local-image-sync-test-key-32-characters";
	private static final UUID ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
	@MockitoBean
	private ImageSyncCommandService commands;
	@MockitoBean
	private ImageSyncQueryService queries;

	@Test
	void storeContractConvertsToStoreOnlyApplicationRequest() throws Exception {
		when(commands.accept(any()))
			.thenReturn(new ImageSyncResponseDto(ID, null, "QUEUED", null, 0, 0, 0, 1, ImageSyncTarget.STORE));
		String body = """
			{"requestId":"00000000-0000-0000-0000-000000000002","storeId":1,"externalId":"123",
				"observedAt":"2026-11-30T00:00:00Z","sourceUrls":[],"replaceMissing":false}
			""";
		mockMvc.perform(post(MenuImageSyncFilter.STORE_PATH).header(MenuImageSyncFilter.HEADER, KEY)
			.contentType("application/json").content(body))
			.andExpect(status().isAccepted()).andExpect(jsonPath("$.storeId").value(1));
		ArgumentCaptor<ImageSyncRequestDto> submitted = ArgumentCaptor.forClass(ImageSyncRequestDto.class);
		verify(commands).accept(submitted.capture());
		assertThat(submitted.getValue().targetType()).isEqualTo(ImageSyncTarget.STORE);
		assertThat(submitted.getValue().menuId()).isNull();
		assertThat(submitted.getValue().replaceMissing()).isFalse();
		when(queries.find(ID, ImageSyncTarget.STORE))
			.thenReturn(new ImageSyncResponseDto(ID, null, "COMPLETED", null, 0, 0, 0, 1, ImageSyncTarget.STORE));
		mockMvc.perform(get(MenuImageSyncFilter.STORE_PATH + "/" + ID).header(MenuImageSyncFilter.HEADER, KEY))
			.andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
	}

	@Test
	void missingKeyAndEncodedPathAreRejected() throws Exception {
		mockMvc.perform(get(MenuImageSyncFilter.STORE_PATH + "/" + ID)).andExpect(status().isUnauthorized());
		mockMvc.perform(get(java.net.URI.create("/internal/dataops/%73tore-images/" + ID)))
			.andExpect(status().isUnauthorized());
		mockMvc.perform(post(MenuImageSyncFilter.STORE_PATH).header(MenuImageSyncFilter.HEADER, KEY)
			.contentType("application/json").content("{}")).andExpect(status().isBadRequest());
	}
}
