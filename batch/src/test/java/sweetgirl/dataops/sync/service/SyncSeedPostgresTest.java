package sweetgirl.dataops.sync.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongConsumer;
import sweetgirl.dataops.sync.dto.response.SeedResultResponse;
import sweetgirl.dataops.sync.entity.StoreSyncState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import sweetgirl.dataops.reconcile.entity.StoreFieldProvenance;
import sweetgirl.dataops.reconcile.repository.StoreFieldProvenanceRepository;
import sweetgirl.dataops.serving.client.ServingReader;
import sweetgirl.dataops.serving.dto.MatchedStore;
import sweetgirl.dataops.serving.dto.UserContributedMenu;
import sweetgirl.dataops.snapshot.concurrency.StoreObservationBarrier;
import sweetgirl.dataops.sync.repository.StoreSyncStateRepository;

@EnabledIfEnvironmentVariable(named = "DATAOPS_BARRIER_TEST_JDBC_URL", matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/.*")
class SyncSeedPostgresTest {
	private JdbcTemplate admin;
	private JdbcTemplate jdbc;
	private String schema;
	private SyncSeedService seed;
	private StoreObservationBarrier barrier;
	private final AtomicReference<LongConsumer> afterWrite = new AtomicReference<>(storeId -> {});

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setup() {
		String base = System.getenv("DATAOPS_BARRIER_TEST_JDBC_URL");
		admin = new JdbcTemplate(new DriverManagerDataSource(base, "postgres", ""));
		schema = "seed_review_" + UUID.randomUUID().toString().replace("-", "");
		admin.execute("CREATE SCHEMA " + schema);
		DriverManagerDataSource source = new DriverManagerDataSource(base + "?currentSchema=" + schema, "postgres", "");
		jdbc = new JdbcTemplate(source);
		jdbc.execute("CREATE TABLE seed_state(store_id bigint PRIMARY KEY)");
		jdbc.execute("CREATE TABLE store_field_provenance(store_id bigint, field text, source text, PRIMARY KEY(store_id,field))");
		barrier = new StoreObservationBarrier(source, source);
		ServingReader reader = mock(ServingReader.class);
		when(reader.findActiveMatchedStores()).thenReturn(List.of(new MatchedStore(1L, "123"), new MatchedStore(2L, "456")));
		when(reader.findUserContributedMenus()).thenReturn(List.of(new UserContributedMenu(1L, 100L), new UserContributedMenu(2L, 200L)));
		ObjectProvider<ServingReader> readers = mock(ObjectProvider.class);
		when(readers.getIfAvailable()).thenReturn(reader);
		StoreSyncStateRepository states = mock(StoreSyncStateRepository.class);
		when(states.findStoreIdsBySource(any())).thenAnswer(call -> jdbc.queryForList("SELECT store_id FROM seed_state", Long.class));
		when(states.saveAll(any())).thenAnswer(call -> {
			for (StoreSyncState state : call.<Iterable<StoreSyncState>>getArgument(0)) jdbc.update("INSERT INTO seed_state VALUES(?)", state.getStoreId());
			return List.of();
		});
		StoreFieldProvenanceRepository provenances = mock(StoreFieldProvenanceRepository.class);
		when(provenances.saveAll(any())).thenAnswer(call -> {
			for (StoreFieldProvenance provenance : call.<Iterable<StoreFieldProvenance>>getArgument(0))
				jdbc.update("INSERT INTO store_field_provenance VALUES(?,?,?) ON CONFLICT(store_id,field) DO UPDATE SET source=excluded.source", provenance.getStoreId(), provenance.getField(), provenance.getSource().name());
			afterWrite.get().accept(call.<List<StoreFieldProvenance>>getArgument(0).get(0).getStoreId());
			return List.of();
		});
		ProxyFactory commandProxy = new ProxyFactory(new SyncSeedCommandService(states, provenances, barrier));
		commandProxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
		ProxyFactory proxy = new ProxyFactory(new SyncSeedService(readers, (SyncSeedCommandService)commandProxy.getProxy()));
		proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
		seed = (SyncSeedService)proxy.getProxy();
	}

	@AfterEach void cleanup() { if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE"); }

	@Test void one_busy_store_is_deferred_without_rolling_back_other_stores() {
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1L)) {
			scope.assertHeld();
			SeedResultResponse result = seed.seed();
			assertThat(result.created()).isEqualTo(2);
			assertThat(result.provenanceDeferredStores()).isEqualTo(1);
			assertThat(result.provenanceBackfilled()).isEqualTo(1);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM seed_state", Integer.class)).isEqualTo(2);
			assertThat(jdbc.queryForList("SELECT store_id FROM store_field_provenance", Long.class)).containsExactly(2L);
		}
		SeedResultResponse retried = seed.seed();
		assertThat(retried.created()).isZero();
		assertThat(retried.provenanceDeferredStores()).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM store_field_provenance", Integer.class)).isEqualTo(2);
	}

	@Test void each_store_commits_and_releases_its_lock_before_the_next_store() throws Exception {
		CountDownLatch written = new CountDownLatch(1), commit = new CountDownLatch(1);
		afterWrite.set(storeId -> {
			if (storeId != 2L) return;
			written.countDown();
			try { assertThat(commit.await(10, TimeUnit.SECONDS)).isTrue(); }
			catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
		});
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<?> result = executor.submit(seed::seed);
			assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(jdbc.queryForList("SELECT store_id FROM store_field_provenance", Long.class)).containsExactly(1L);
			try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1L)) { scope.assertHeld(); }
			assertThatThrownBy(() -> barrier.lockApproval(2L)).isInstanceOf(CannotAcquireLockException.class);
			commit.countDown();
			result.get(10, TimeUnit.SECONDS);
			try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(2L)) {
				scope.assertHeld();
				assertThat(jdbc.queryForObject("SELECT source FROM store_field_provenance WHERE store_id=2", String.class)).isEqualTo("USER");
			}
		} finally { commit.countDown(); executor.shutdownNow(); }
	}

	@Test void failed_store_rolls_back_only_its_work_and_can_be_retried() {
		afterWrite.set(storeId -> { if (storeId == 2L) throw new IllegalStateException("seed interrupted"); });
		assertThatThrownBy(seed::seed).hasMessage("seed interrupted");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM seed_state", Integer.class)).isEqualTo(2);
		assertThat(jdbc.queryForList("SELECT store_id FROM store_field_provenance", Long.class)).containsExactly(1L);
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(2L)) { scope.assertHeld(); }
		afterWrite.set(storeId -> {});
		assertThat(seed.seed().provenanceDeferredStores()).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM store_field_provenance", Integer.class)).isEqualTo(2);
	}
}
