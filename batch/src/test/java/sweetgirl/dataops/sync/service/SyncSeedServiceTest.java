package sweetgirl.dataops.sync.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MatchedStore;
import sweetgirl.dataops.serving.dto.UserContributedMenu;
import sweetgirl.dataops.serving.exception.ServingException;
import sweetgirl.dataops.sync.dto.response.SeedResultResponse;

@ExtendWith(MockitoExtension.class)
class SyncSeedServiceTest {
	@Mock private ObjectProvider<ServingReader> servingReaderProvider;
	@Mock private ServingReader reader;
	@Mock private SyncSeedCommandService commands;
	@InjectMocks private SyncSeedService service;

	@Test void missing_reader_fails_before_seeding() {
		assertThatThrownBy(service::seed).isInstanceOf(ServingException.class);
		then(commands).shouldHaveNoInteractions();
	}

	@Test void state_and_per_store_backfill_counts_are_reported() {
		given(servingReaderProvider.getIfAvailable()).willReturn(reader);
		given(reader.findActiveMatchedStores()).willReturn(List.of(new MatchedStore(1L, "123"), new MatchedStore(2L, "456")));
		given(commands.createMissingStates(any())).willReturn(1);
		given(reader.findUserContributedMenus()).willReturn(List.of(new UserContributedMenu(1L, 100L), new UserContributedMenu(1L, 101L)));
		given(commands.backfillUserMenus(eq(1L), any())).willReturn(2);
		assertThat(service.seed()).isEqualTo(new SeedResultResponse(2, 1, 1, 2, 0));
		then(commands).should().backfillUserMenus(1L, List.of(new UserContributedMenu(1L, 100L), new UserContributedMenu(1L, 101L)));
	}

	@Test void one_busy_store_is_deferred_and_other_stores_continue() {
		given(servingReaderProvider.getIfAvailable()).willReturn(reader);
		given(reader.findUserContributedMenus()).willReturn(List.of(new UserContributedMenu(1L, 100L), new UserContributedMenu(2L, 200L)));
		given(commands.backfillUserMenus(eq(1L), any())).willThrow(new CannotAcquireLockException("busy"));
		given(commands.backfillUserMenus(eq(2L), any())).willReturn(1);
		SeedResultResponse result = service.seed();
		assertThat(result.provenanceBackfilled()).isEqualTo(1);
		assertThat(result.provenanceDeferredStores()).isEqualTo(1);
	}

	@Test void unexpected_storage_failure_is_not_reported_as_a_busy_store() {
		given(servingReaderProvider.getIfAvailable()).willReturn(reader);
		given(reader.findUserContributedMenus()).willReturn(List.of(new UserContributedMenu(1L, 100L)));
		given(commands.backfillUserMenus(eq(1L), any())).willThrow(new IllegalStateException("storage failed"));
		assertThatThrownBy(service::seed).hasMessage("storage failed");
	}
}
