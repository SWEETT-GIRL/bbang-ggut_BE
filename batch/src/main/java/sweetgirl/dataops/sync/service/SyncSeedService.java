package sweetgirl.dataops.sync.service;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.code.ServingErrorCode;
import sweetgirl.dataops.serving.dto.MatchedStore;
import sweetgirl.dataops.serving.dto.UserContributedMenu;
import sweetgirl.dataops.serving.exception.ServingException;
import sweetgirl.dataops.sync.dto.response.SeedResultResponse;

@Slf4j
@Service
@RequiredArgsConstructor
public class SyncSeedService {
	private final ObjectProvider<ServingReader> servingReaderProvider;
	private final SyncSeedCommandService commands;

	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public SeedResultResponse seed() {
		ServingReader reader = servingReaderProvider.getIfAvailable();
		if (reader == null) throw new ServingException(ServingErrorCode.PROD_DB_NOT_CONFIGURED);
		List<MatchedStore> matched = reader.findActiveMatchedStores();
		int created = commands.createMissingStates(matched);
		Map<Long, List<UserContributedMenu>> byStore = reader.findUserContributedMenus().stream()
			.collect(Collectors.groupingBy(UserContributedMenu::storeId, TreeMap::new, Collectors.toList()));
		long backfilled = 0, deferred = 0;
		for (Map.Entry<Long, List<UserContributedMenu>> entry : byStore.entrySet()) {
			try {
				backfilled += commands.backfillUserMenus(entry.getKey(), entry.getValue());
			} catch (CannotAcquireLockException busy) {
				deferred++;
				log.info("USER 출처 시딩 연기 — store={}, 다음 시딩에서 재확인", entry.getKey());
			}
		}
		log.info("시딩 완료 — 매칭 {}건, 신규 {}건, USER 출처 {}건, 사용 중으로 연기 {}개 가게",
			matched.size(), created, backfilled, deferred);
		return new SeedResultResponse(matched.size(), created, matched.size() - created, backfilled, deferred);
	}
}
