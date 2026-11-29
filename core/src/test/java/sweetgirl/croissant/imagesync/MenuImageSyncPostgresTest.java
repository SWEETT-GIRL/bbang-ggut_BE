package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import sweetgirl.croissant.common.enums.MimeType;
import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.external.aws.repository.S3KeyReferenceJdbcRepository;
import sweetgirl.croissant.external.aws.util.ImageDownloader;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.repository.MenuImageAssetRepository;
import sweetgirl.croissant.imagesync.repository.MenuImageSyncRepository;
import sweetgirl.croissant.imagesync.service.MenuImageSyncWorker;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DATAOPS_IMAGE_TEST_URL", matches = MenuImageSyncPostgresTest.LOCAL_DATABASE_URL)
class MenuImageSyncPostgresTest {
	static final String LOCAL_DATABASE_URL = "jdbc:postgresql://127.0.0.1:25488/image_sync_test";
	private static final String SOURCE = "https://ldb-phinf.pstatic.net/test/new.jpg";
	private JdbcTemplate jdbc;
	private MenuImageSyncRepository requests;
	private MenuImageAssetRepository assets;
	private MenuImageSyncWorker worker;
	private ImageDownloader downloader;
	private S3Service storage;
	private S3KeyReferenceJdbcRepository references;

	@BeforeEach
	void setup() {
		DriverManagerDataSource source = new DriverManagerDataSource(System.getenv("DATAOPS_IMAGE_TEST_URL"),
			"postgres", "");
		jdbc = new JdbcTemplate(source);
		assertThat(jdbc.queryForObject(
			"SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()",
			String.class))
			.isEqualTo("dataops-image-sync-disposable");
		jdbc.execute("DROP SCHEMA public CASCADE");
		jdbc.execute("CREATE SCHEMA public");
		jdbc.execute("CREATE TABLE store(id bigint PRIMARY KEY,naver_place_id text,status text)");
		jdbc.execute(
			"CREATE TABLE menu(id bigint PRIMARY KEY,store_id bigint,name text,"
				+ "created_by_member_id bigint,deleted_at timestamp)");
		jdbc.execute(
			"""
					CREATE TABLE menu_image_file(id bigserial PRIMARY KEY,menu_id bigint,
					name text,mime_type text,aws_key text,
						source_url text,display_order integer,processing_status text,
					resized_key_320 text,resized_key_640 text,
						resized_key_1024 text,created_at timestamp,updated_at timestamp,UNIQUE(menu_id,source_url))
					""");
		jdbc.execute("CREATE TABLE store_image_file(aws_key text)");
		jdbc.execute("CREATE TABLE bread_record_photo(aws_key text)");
		new ResourceDatabasePopulator(new ClassPathResource("db/migration/V20261130110000__create_menu_image_sync.sql"))
			.execute(source);
		jdbc.update("INSERT INTO store VALUES(1,'123','ACTIVE')");
		jdbc.update("INSERT INTO menu VALUES(10,1,'소금빵',null,null)");
		DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
		requests = new MenuImageSyncRepository(jdbc, manager, JsonMapper.builder().build());
		assets = new MenuImageAssetRepository(jdbc, manager, requests, JsonMapper.builder().build());
		downloader = mock(ImageDownloader.class);
		storage = mock(S3Service.class);
		references = mock(S3KeyReferenceJdbcRepository.class);
		when(references.findProtectedKeys()).thenReturn(List.of());
		when(downloader.download(anyString()))
			.thenReturn(ImageDownloader.Result.success(new byte[] {1, 2, 3}, MimeType.IMAGE_JPEG));
		worker = new MenuImageSyncWorker(jdbc, requests, assets, downloader, storage, references);
	}

	@Test
	void replacementWaitsForCallbackAndRetryDoesNotDuplicate() {
		oldImage();
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		assertThat(keys()).containsExactly("menus/old");
		assertThat(requests.response(request.requestId()).status()).isEqualTo("WAITING");
		String key = complete(request);
		assertThat(keys()).containsExactly(key);
		assertThat(requests.accept(request).status()).isEqualTo("COMPLETED");
		worker.runOnce(request.requestId());
		assertThat(keys()).containsExactly(key);
		verify(storage, times(1)).putObject(anyString(), any(), any());
		verify(storage).deleteObject("menus/old");
		verify(storage).deleteObject("resized/1024/menus/old");
	}

	@Test
	void failedUploadCanRestartWithSameReservedKey() {
		oldImage();
		doThrow(new IllegalStateException("lost upload response")).doNothing().when(storage).putObject(anyString(),
			any(), any());
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		String reserved = assets.assets(request.requestId()).get(0).key();
		assertThat(keys()).containsExactly("menus/old");
		assertThat(requests.response(request.requestId()).status()).isEqualTo("RETRY");
		MenuImageSyncWorker restarted = new MenuImageSyncWorker(jdbc, requests, assets, downloader, storage,
			references);
		restarted.runOnce(request.requestId());
		assertThat(assets.assets(request.requestId()).get(0).key()).isEqualTo(reserved);
		complete(request);
		assertThat(keys()).containsExactly(reserved);
	}

	@Test
	void failedLambdaKeepsOldImageAndRetriesWithNewKey() {
		oldImage();
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		String failed = assets.assets(request.requestId()).get(0).key();
		assets.callback(failed, "FAILED");
		worker.runOnce(request.requestId());
		assertThat(keys()).containsExactly("menus/old");
		assertThat(assets.assets(request.requestId()).get(0).key()).isNotEqualTo(failed);
		complete(request);
		verify(storage).deleteObject(failed);
	}

	@Test
	void cleanupFailureResumesAfterCommittedReplacement() {
		oldImage();
		doThrow(new IllegalStateException("temporary delete failure")).doNothing().when(storage)
			.deleteObject("menus/old");
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		String key = complete(request);
		assertThat(keys()).containsExactly(key);
		assertThat(requests.response(request.requestId()).status()).isEqualTo("CLEANUP");
		worker.runOnce(request.requestId());
		assertThat(requests.response(request.requestId()).status()).isEqualTo("COMPLETED");
		verify(storage, times(1)).putObject(anyString(), any(), any());
	}

	@Test
	void deletedMenuCleansOnlyAutomaticPhotosAndProtectsSharedFiles() {
		oldImage();
		jdbc.update("INSERT INTO menu_image_file(menu_id,aws_key,processing_status) VALUES(10,'menus/user','DONE')");
		jdbc.update("INSERT INTO bread_record_photo VALUES('menus/old')");
		jdbc.update("UPDATE menu SET deleted_at=now() WHERE id=10");
		MenuImageSyncRequest request = request(true);
		requests.accept(request);
		worker.runOnce(request.requestId());
		assertThat(keys()).containsExactly("menus/user");
		assertThat(
			jdbc.queryForObject("SELECT status FROM menu_image_sync_cleanup WHERE aws_key='menus/old'", String.class))
			.isEqualTo("REFERENCED");
		verify(storage, times(0)).deleteObject(anyString());
	}

	@Test
	void staleCallbackAndRequestCannotReplaceNewestImage() {
		MenuImageSyncRequest first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String staleKey = assets.assets(first.requestId()).get(0).key();
		MenuImageSyncRequest newest = request(false);
		requests.accept(newest);
		worker.runOnce(newest.requestId());
		String latestKey = complete(newest);
		assets.callback(staleKey, "DONE");
		worker.runOnce(first.requestId());
		assertThat(keys()).containsExactly(latestKey);
		assertThat(requests.response(first.requestId()).status()).isEqualTo("SUPERSEDED");
		assets.callback(staleKey, "DONE");
		worker.runOnce(first.requestId());
		assertThat(keys()).containsExactly(latestKey);
		verify(storage, times(2)).deleteObject(staleKey);
	}

	@Test
	void parallelDuplicateAdmissionCreatesOneRequestAndRejectsChangedPayload() throws Exception {
		MenuImageSyncRequest request = request(false);
		java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(4);
		try {
			List<Callable<String>> calls = IntStream.range(0, 12)
				.mapToObj(index -> (Callable<String>)() -> requests.accept(request).status()).toList();
			for (java.util.concurrent.Future<String> result : executor.invokeAll(calls)) {
				assertThat(result.get()).isEqualTo("QUEUED");
			}
		} finally {
			executor.shutdownNow();
		}
		assertThat(jdbc.queryForObject("SELECT count(*) FROM menu_image_sync_request", Integer.class)).isEqualTo(1);
		MenuImageSyncRequest changed = new MenuImageSyncRequest(request.requestId(), 1, 10, "123", "소금빵",
			request.observedAt(), false, List.of());
		assertThatThrownBy(() -> requests.accept(changed)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void sameUrlContentChangeIsReplacedButIdenticalContentIsReused() {
		MenuImageSyncRequest first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String original = complete(first);
		MenuImageSyncRequest same = request(false);
		requests.accept(same);
		worker.runOnce(same.requestId());
		assertThat(keys()).containsExactly(original);
		verify(storage, times(1)).putObject(anyString(), any(), any());
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {9}, MimeType.IMAGE_JPEG));
		MenuImageSyncRequest changed = request(false);
		requests.accept(changed);
		worker.runOnce(changed.requestId());
		String replacement = complete(changed);
		assertThat(replacement).isNotEqualTo(original);
		assertThat(keys()).containsExactly(replacement);
	}

	@Test
	void changedImageBaselineHoldsAndLeavesOtherWritersImage() {
		oldImage();
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		jdbc.update("UPDATE menu_image_file SET aws_key='menus/admin-changed' WHERE aws_key='menus/old'");
		complete(request);
		assertThat(keys()).containsExactly("menus/admin-changed");
		assertThat(requests.response(request.requestId()).status()).isEqualTo("HELD");
	}

	@Test
	void callbackRacingWithCleanupCannotLoseTheNewCleanupRequest() {
		MenuImageSyncRequest first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String oldKey = complete(first);
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {8}, MimeType.IMAGE_JPEG));
		MenuImageSyncRequest next = request(false);
		requests.accept(next);
		worker.runOnce(next.requestId());
		String newKey = assets.assets(next.requestId()).get(0).key();
		assets.callback(newKey, "DONE");
		assets.finish(next);
		MenuImageAssetRepository.Cleanup deletion = assets.pendingCleanup(next.requestId()).get(0);
		assets.callback(oldKey, "DONE");
		assets.cleaned(deletion, false);
		assertThat(assets.pendingCleanup(next.requestId())).hasSize(1);
		worker.runOnce(next.requestId());
		assertThat(assets.pendingCleanup(next.requestId())).isEmpty();
		assertThat(keys()).containsExactly(newKey);
	}

	@Test
	void restartAfterSwitchBeforeCleanupAndDuplicateWorkersHaveOneEffect() throws Exception {
		oldImage();
		MenuImageSyncRequest request = request(false);
		requests.accept(request);
		java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(4);
		try {
			List<Callable<Void>> calls = IntStream.range(0, 8).mapToObj(index -> (Callable<Void>)() -> {
				worker.runOnce(request.requestId());
				return null;
			}).toList();
			for (java.util.concurrent.Future<Void> result : executor.invokeAll(calls)) {
				result.get();
			}
		} finally {
			executor.shutdownNow();
		}
		verify(storage, times(1)).putObject(anyString(), any(), any());
		String key = assets.assets(request.requestId()).get(0).key();
		assets.callback(key, "DONE");
		assets.finish(request);
		assertThat(keys()).containsExactly(key);
		assertThat(requests.response(request.requestId()).status()).isEqualTo("CLEANUP");
		new MenuImageSyncWorker(jdbc, requests, assets, downloader, storage, references).runOnce(request.requestId());
		assertThat(requests.response(request.requestId()).status()).isEqualTo("COMPLETED");
		verify(storage).deleteObject("menus/old");
	}

	private void oldImage() {
		jdbc.update(
			"INSERT INTO menu_image_file(menu_id,aws_key,source_url,processing_status) VALUES(10,'menus/old','https://ldb-phinf.pstatic.net/old','DONE')");
	}

	@Test
	void eachRequestWaitsForItsOwnCleanupEvenIfTheKeyWasPreviouslyProtected() {
		MenuImageSyncRequest first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String key = complete(first);
		String hash = assets.assets(first.requestId()).get(0).hash();
		MenuImageSyncRequest second = request(false);
		requests.accept(second);
		assets.prepare(second, 0, hash, MimeType.IMAGE_JPEG);
		MenuImageSyncRequest third = request(false);
		requests.accept(third);
		worker.runOnce(second.requestId());
		assertThat(requests.response(second.requestId()).status()).isEqualTo("SUPERSEDED");
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {7}, MimeType.IMAGE_JPEG));
		doThrow(new IllegalStateException("delete interrupted")).doNothing().when(storage).deleteObject(key);
		worker.runOnce(third.requestId());
		complete(third);
		assertThat(requests.response(third.requestId()).status()).isEqualTo("CLEANUP");
		assertThat(requests.response(third.requestId()).cleanupPending()).isEqualTo(1);
		worker.runOnce(third.requestId());
		assertThat(requests.response(third.requestId()).status()).isEqualTo("COMPLETED");
	}

	private MenuImageSyncRequest request(boolean deleted) {
		return new MenuImageSyncRequest(UUID.randomUUID(), 1, 10, "123", "소금빵", OffsetDateTime.now(), deleted,
			deleted ? List.of() : List.of(SOURCE));
	}

	private String complete(MenuImageSyncRequest request) {
		String key = assets.assets(request.requestId()).get(0).key();
		assets.callback(key, "DONE");
		worker.runOnce(request.requestId());
		return key;
	}

	private List<String> keys() {
		return jdbc.queryForList("SELECT aws_key FROM menu_image_file ORDER BY id", String.class);
	}
}
