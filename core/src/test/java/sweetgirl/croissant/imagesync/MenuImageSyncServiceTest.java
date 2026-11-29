package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.repository.MenuImageSyncRepository;
import sweetgirl.croissant.imagesync.service.MenuImageSyncCommandService;
import sweetgirl.croissant.imagesync.service.MenuImageSyncQueryService;

class MenuImageSyncServiceTest {
	@Test
	void requestRejectsForeignSourcesAndContradictoryDeletion() {
		for (String source : List.of("http://ldb-phinf.pstatic.net/x", "https://ldb-phinf.pstatic.net.evil/x",
			"https://user@ldb-phinf.pstatic.net/x", "https://127.0.0.1/x")) {
			assertThatThrownBy(() -> MenuImageSyncRequest.verifySource(source))
				.isInstanceOf(IllegalArgumentException.class);
		}
		MenuImageSyncRequest request = new MenuImageSyncRequest(UUID.randomUUID(), 1, 10, "123", "소금빵",
			OffsetDateTime.now(), true,
			List.of("https://ldb-phinf.pstatic.net/x"));
		assertThatThrownBy(request::verify).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void servicesReturnPersistedProgressAndPropagateConflicts() {
		MenuImageSyncRepository repository = mock(MenuImageSyncRepository.class);
		MenuImageSyncRequest request = new MenuImageSyncRequest(UUID.randomUUID(), 1, 10, "123", "소금빵",
			OffsetDateTime.now(), false, List.of());
		MenuImageSyncResponse result = new MenuImageSyncResponse(request.requestId(), 10, "QUEUED", null, 0, 0, 0);
		when(repository.accept(request)).thenReturn(result).thenThrow(new IllegalArgumentException("conflict"));
		when(repository.response(request.requestId())).thenReturn(result)
			.thenThrow(new IllegalArgumentException("missing"));
		MenuImageSyncCommandService commands = new MenuImageSyncCommandService(repository);
		MenuImageSyncQueryService queries = new MenuImageSyncQueryService(repository);
		assertThat(commands.accept(request)).isEqualTo(result);
		assertThat(queries.find(request.requestId())).isEqualTo(result);
		assertThatThrownBy(() -> commands.accept(request)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> queries.find(request.requestId())).isInstanceOf(IllegalArgumentException.class);
	}
}
