package sweetgirl.dataops.sync.service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import sweetgirl.dataops.reconcile.entity.StoreFieldProvenance;
import sweetgirl.dataops.reconcile.enums.ProvenanceSource;
import sweetgirl.dataops.reconcile.repository.StoreFieldProvenanceRepository;
import sweetgirl.dataops.serving.dto.MatchedStore;
import sweetgirl.dataops.serving.dto.UserContributedMenu;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.sync.entity.StoreSyncState;
import sweetgirl.dataops.sync.enums.SyncSource;
import sweetgirl.dataops.sync.enums.SyncTier;
import sweetgirl.dataops.sync.repository.StoreSyncStateRepository;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.REQUIRES_NEW)
public class SyncSeedCommandService {
	private final StoreSyncStateRepository states;
	private final StoreFieldProvenanceRepository provenances;
	private final StoreObservationBarrier barrier;

	public int createMissingStates(List<MatchedStore> matchedStores) {
		Set<Long> existing = new HashSet<>(states.findStoreIdsBySource(SyncSource.NAVER));
		List<StoreSyncState> additions = matchedStores.stream().filter(store -> !existing.contains(store.storeId()))
			.map(store -> StoreSyncState.builder().storeId(store.storeId()).source(SyncSource.NAVER)
				.externalId(store.naverPlaceId()).tier(SyncTier.T1).build()).toList();
		states.saveAll(additions);
		return additions.size();
	}

	public int backfillUserMenus(long storeId, List<UserContributedMenu> menus) {
		if (menus.stream().anyMatch(menu -> menu.storeId() != storeId))
			throw new IllegalArgumentException("One store per provenance transaction required");
		// 한 가게의 USER 출처를 커밋할 때까지 승인과 관측을 차단한다.
		barrier.lockObservation(storeId);
		List<StoreFieldProvenance> additions = menus.stream().map(menu -> StoreFieldProvenance.builder()
			.storeId(storeId).field(StoreFieldProvenance.menuField(menu.menuId())).source(ProvenanceSource.USER).build()).toList();
		provenances.saveAll(additions);
		return additions.size();
	}
}
