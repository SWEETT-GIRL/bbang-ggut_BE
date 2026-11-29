package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.service.ImageSyncCommandService;
import sweetgirl.croissant.imagesync.service.ImageSyncQueryService;

class MenuImageSyncServiceTest {
	@Test
	void requestRejectsForeignSourcesAndContradictoryDeletion() {
		for (String source : List.of("http://ldb-phinf.pstatic.net/x", "https://ldb-phinf.pstatic.net.evil/x",
			"https://user@ldb-phinf.pstatic.net/x", "https://127.0.0.1/x")) {
			assertThatThrownBy(() -> ImageSourcePolicy.verify(source))
				.isInstanceOf(sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest.class);
		}
		ImageSyncRequestDto request = new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵",
			OffsetDateTime.now(), true,
			List.of("https://ldb-phinf.pstatic.net/x"));
		assertThatThrownBy(request::verify)
			.isInstanceOf(sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest.class);
	}

	@Test
	void servicesReturnPersistedProgressAndPropagateConflicts() {
		ImageSyncRepository repository = mock(ImageSyncRepository.class);
		ImageSyncRequestDto request = new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵",
			OffsetDateTime.now(), false, List.of());
		ImageSyncResponseDto result = new ImageSyncResponseDto(request.requestId(), 10, "QUEUED", null, 0, 0, 0);
		when(repository.accept(request)).thenReturn(result).thenThrow(new IllegalArgumentException("conflict"));
		when(repository.response(request.requestId())).thenReturn(result)
			.thenThrow(new IllegalArgumentException("missing"));
		ImageSyncCommandService commands = new ImageSyncCommandService(repository);
		ImageSyncQueryService queries = new ImageSyncQueryService(repository);
		assertThat(commands.accept(request)).isEqualTo(result);
		assertThat(queries.find(request.requestId(), sweetgirl.croissant.imagesync.dto.ImageSyncTarget.MENU))
			.isEqualTo(result);
		assertThatThrownBy(() -> commands.accept(request)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(
			() -> queries.find(request.requestId(), sweetgirl.croissant.imagesync.dto.ImageSyncTarget.MENU))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void wrongTargetCannotReadAnotherImageDomain() {
		ImageSyncRepository repository = mock(ImageSyncRepository.class);
		UUID id = UUID.randomUUID();
		when(repository.response(id)).thenReturn(new ImageSyncResponseDto(id, 10, "COMPLETED", null, 0, 0, 0));
		assertThatThrownBy(() -> new ImageSyncQueryService(repository).find(id,
			sweetgirl.croissant.imagesync.dto.ImageSyncTarget.STORE))
			.isInstanceOf(org.springframework.dao.EmptyResultDataAccessException.class);
	}

	@Test
	void futureObservationAndUnsupportedStoreUrlAreInvalidInput() {
		ImageSyncRequestDto future = new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵",
			OffsetDateTime.now().plusHours(1), false, List.of());
		assertThatThrownBy(future::verify)
			.isInstanceOf(sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest.class);
		ImageSyncRequestDto store = new sweetgirl.croissant.imagesync.dto.StoreImageSyncRequest(UUID.randomUUID(), 1,
			"123", OffsetDateTime.now(), List.of("https://untrusted.example/photo"), true).toDto();
		assertThatThrownBy(store::verify)
			.isInstanceOf(sweetgirl.croissant.imagesync.exception.ImageSyncException.InvalidRequest.class);
	}

}
