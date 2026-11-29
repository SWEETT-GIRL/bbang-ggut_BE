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
	private final AtomicReference<Runnable> afterWrite = new AtomicReference<>(() -> {});

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setup() {
		String base = System.getenv("DATAOPS_BARRIER_TEST_JDBC_URL");
		admin = new JdbcTemplate(new DriverManagerDataSource(base, "postgres", ""));
		schema = "seed_review_" + UUID.randomUUID().toString().replace("-", "");
		admin.execute("CREATE SCHEMA " + schema);
		DriverManagerDataSource source = new DriverManagerDataSource(base + "?currentSchema=" + schema, "postgres", "");
		jdbc = new JdbcTemplate(source);
		jdbc.execute("CREATE TABLE seed_state(store_id bigint)");
		jdbc.execute("CREATE TABLE store_field_provenance(store_id bigint, field text, source text)");
		barrier = new StoreObservationBarrier(source, source);
		ServingReader reader = mock(ServingReader.class);
		when(reader.findActiveMatchedStores()).thenReturn(List.of(new MatchedStore(1L, "123")));
		when(reader.findUserContributedMenus()).thenReturn(List.of(new UserContributedMenu(1L, 100L)));
		ObjectProvider<ServingReader> readers = mock(ObjectProvider.class);
		when(readers.getIfAvailable()).thenReturn(reader);
		StoreSyncStateRepository states = mock(StoreSyncStateRepository.class);
		when(states.findStoreIdsBySource(any())).thenReturn(List.of());
		when(states.saveAll(any())).thenAnswer(call -> { jdbc.update("INSERT INTO seed_state VALUES(1)"); return List.of(); });
		StoreFieldProvenanceRepository provenances = mock(StoreFieldProvenanceRepository.class);
		when(provenances.saveAll(any())).thenAnswer(call -> {
			for (StoreFieldProvenance provenance : call.<Iterable<StoreFieldProvenance>>getArgument(0))
				jdbc.update("INSERT INTO store_field_provenance VALUES(?,?,?)", provenance.getStoreId(), provenance.getField(), provenance.getSource().name());
			afterWrite.get().run();
			return List.of();
		});
		ProxyFactory proxy = new ProxyFactory(new SyncSeedService(readers, states, provenances, barrier));
		proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
		seed = (SyncSeedService)proxy.getProxy();
	}

	@AfterEach void cleanup() { if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE"); }

	@Test void approval_in_progress_rolls_back_seed_and_user_backfill() {
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1L)) {
			scope.assertHeld();
			assertThatThrownBy(seed::seed).isInstanceOf(CannotAcquireLockException.class);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM seed_state", Integer.class)).isZero();
			assertThat(jdbc.queryForObject("SELECT count(*) FROM store_field_provenance", Integer.class)).isZero();
		}
		assertThat(seed.seed().provenanceBackfilled()).isEqualTo(1);
	}

	@Test void user_backfill_holds_the_barrier_until_commit() throws Exception {
		CountDownLatch written = new CountDownLatch(1), commit = new CountDownLatch(1);
		afterWrite.set(() -> {
			written.countDown();
			try { assertThat(commit.await(10, TimeUnit.SECONDS)).isTrue(); }
			catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
		});
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<?> result = executor.submit(seed::seed);
			assertThat(written.await(10, TimeUnit.SECONDS)).isTrue();
			assertThat(jdbc.queryForObject("SELECT count(*) FROM store_field_provenance", Integer.class)).isZero();
			assertThatThrownBy(() -> barrier.lockApproval(1L)).isInstanceOf(CannotAcquireLockException.class);
			commit.countDown();
			result.get(10, TimeUnit.SECONDS);
			try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1L)) {
				scope.assertHeld();
				assertThat(jdbc.queryForObject("SELECT source FROM store_field_provenance", String.class)).isEqualTo("USER");
			}
		} finally { commit.countDown(); executor.shutdownNow(); }
	}

	@Test void failed_seed_rolls_back_provenance_and_releases_the_barrier() {
		afterWrite.set(() -> { throw new IllegalStateException("seed interrupted"); });
		assertThatThrownBy(seed::seed).hasMessage("seed interrupted");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM store_field_provenance", Integer.class)).isZero();
		try (StoreObservationBarrier.ApprovalScope scope = barrier.lockApproval(1L)) { scope.assertHeld(); }
	}
}
