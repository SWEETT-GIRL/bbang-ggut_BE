package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncTarget;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import sweetgirl.croissant.imagesync.repository.ImageAssetRepository;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.service.ImageSyncWorker;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DATAOPS_IMAGE_TEST_URL", matches = MenuImageSyncPostgresTest.LOCAL_DATABASE_URL)
class MenuImageSyncPostgresTest {
	static final String LOCAL_DATABASE_URL = "jdbc:postgresql://127.0.0.1:25488/image_sync_test";
	private static final String SOURCE = "https://ldb-phinf.pstatic.net/test/new.jpg";
	private JdbcTemplate jdbc;
	private ImageSyncRepository requests;
	private ImageAssetRepository assets;
	private ImageSyncWorker worker;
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
		jdbc.execute("CREATE TABLE store_image_file (LIKE menu_image_file INCLUDING DEFAULTS)");
		jdbc.execute("ALTER TABLE store_image_file RENAME COLUMN menu_id TO store_id");
		jdbc.execute("ALTER TABLE store_image_file ADD UNIQUE(store_id,source_url)");
		jdbc.execute("CREATE TABLE bread_record_photo(aws_key text)");
		new ResourceDatabasePopulator(new ClassPathResource("db/migration/V20261130110000__create_menu_image_sync.sql"),
			new ClassPathResource("db/migration/V20261130150000__image_sync_dispatch.sql"))
			.execute(source);
		jdbc.update("INSERT INTO store VALUES(1,'123','ACTIVE')");
		jdbc.update("INSERT INTO menu VALUES(10,1,'소금빵',null,null)");
		DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
		requests = new ImageSyncRepository(jdbc, manager, JsonMapper.builder().build());
		assets = new ImageAssetRepository(jdbc, manager, requests, JsonMapper.builder().build());
		downloader = mock(ImageDownloader.class);
		storage = mock(S3Service.class);
		references = mock(S3KeyReferenceJdbcRepository.class);
		when(references.findProtectedKeys()).thenReturn(List.of());
		when(downloader.download(anyString()))
			.thenReturn(ImageDownloader.Result.success(new byte[] {1, 2, 3}, MimeType.IMAGE_JPEG));
		worker = new ImageSyncWorker(jdbc, requests, assets, downloader, storage, references);
	}

	@Test
	void retryCreatesANewDispatchAndAnOldDeliveryCannotBypassItsDeadline() {
		ImageSyncRequestDto request = request(false);
		requests.accept(request);
		ImageSyncRepository.Dispatch first = requests.dispatchable().get(0);
		assertThat(requests.dispatchable()).containsExactly(first);
		requests.markDispatched(first);
		assertThat(requests.dispatchable()).isEmpty();
		requests.state(request.requestId(), "RETRY", "PROCESSING_RETRY", 60);
		assertThat(worker.runDispatched(first)).isTrue();
		assertThat(requests.dispatchable()).isEmpty();
		verifyNoInteractions(downloader);
		jdbc.update("UPDATE menu_image_sync_request SET next_attempt_at=now() WHERE request_id=?", request.requestId());
		assertThat(requests.dispatchable()).containsExactly(
			new ImageSyncRepository.Dispatch(request.requestId(), request.storeId(), first.generation() + 1));
	}

	@Test
	void replacementWaitsForCallbackAndRetryDoesNotDuplicate() {
		oldImage();
		ImageSyncRequestDto request = request(false);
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
		ImageSyncRequestDto request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		String reserved = assets.assets(request.requestId()).get(0).key();
		assertThat(keys()).containsExactly("menus/old");
		assertThat(requests.response(request.requestId()).status()).isEqualTo("RETRY");
		ImageSyncWorker restarted = new ImageSyncWorker(jdbc, requests, assets, downloader, storage,
			references);
		restarted.runOnce(request.requestId());
		assertThat(assets.assets(request.requestId()).get(0).key()).isEqualTo(reserved);
		complete(request);
		assertThat(keys()).containsExactly(reserved);
	}

	@Test
	void failedLambdaKeepsOldImageAndRetriesWithNewKey() {
		oldImage();
		ImageSyncRequestDto request = request(false);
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
		ImageSyncRequestDto request = request(false);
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
		ImageSyncRequestDto request = request(true);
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
		ImageSyncRequestDto first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String staleKey = assets.assets(first.requestId()).get(0).key();
		ImageSyncRequestDto newest = request(false);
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
		ImageSyncRequestDto request = request(false);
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
		ImageSyncRequestDto changed = new ImageSyncRequestDto(request.requestId(), 1, 10, "123", "소금빵",
			request.observedAt(), false, List.of());
		assertThatThrownBy(() -> requests.accept(changed)).isInstanceOf(ImageSyncException.Conflict.class);
	}

	@Test
	void sameUrlContentChangeIsReplacedButIdenticalContentIsReused() {
		ImageSyncRequestDto first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String original = complete(first);
		ImageSyncRequestDto same = request(false);
		requests.accept(same);
		worker.runOnce(same.requestId());
		assertThat(keys()).containsExactly(original);
		verify(storage, times(1)).putObject(anyString(), any(), any());
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {9}, MimeType.IMAGE_JPEG));
		ImageSyncRequestDto changed = request(false);
		requests.accept(changed);
		worker.runOnce(changed.requestId());
		String replacement = complete(changed);
		assertThat(replacement).isNotEqualTo(original);
		assertThat(keys()).containsExactly(replacement);
	}

	@Test
	void changedImageBaselineHoldsAndLeavesOtherWritersImage() {
		oldImage();
		ImageSyncRequestDto request = request(false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		jdbc.update("UPDATE menu_image_file SET aws_key='menus/admin-changed' WHERE aws_key='menus/old'");
		complete(request);
		assertThat(keys()).containsExactly("menus/admin-changed");
		assertThat(requests.response(request.requestId()).status()).isEqualTo("HELD");
	}

	@Test
	void callbackRacingWithCleanupCannotLoseTheNewCleanupRequest() {
		ImageSyncRequestDto first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String oldKey = complete(first);
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {8}, MimeType.IMAGE_JPEG));
		ImageSyncRequestDto next = request(false);
		requests.accept(next);
		worker.runOnce(next.requestId());
		String newKey = assets.assets(next.requestId()).get(0).key();
		assets.callback(newKey, "DONE");
		assets.finish(next);
		ImageAssetRepository.Cleanup deletion = assets.pendingCleanup(next.requestId()).get(0);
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
		ImageSyncRequestDto request = request(false);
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
		new ImageSyncWorker(jdbc, requests, assets, downloader, storage, references).runOnce(request.requestId());
		assertThat(requests.response(request.requestId()).status()).isEqualTo("COMPLETED");
		verify(storage).deleteObject("menus/old");
	}

	@Test
	void storesReplaceOnlyAfterCallbackAndPreserveUserPhotosAcrossCleanupRestart() {
		jdbc.update(
			"INSERT INTO store_image_file(store_id,aws_key,source_url,processing_status) VALUES(1,'stores/old','https://ldb-phinf.pstatic.net/old','DONE'),(1,'stores/user',null,'DONE')");
		ImageSyncRequestDto request = storeRequest(List.of(SOURCE), true);
		requests.accept(request);
		worker.runOnce(request.requestId());
		assertThat(storeKeys()).containsExactly("stores/old", "stores/user");
		String key = assets.assets(request.requestId()).get(0).key();
		assertThat(key).startsWith("stores/1/dataops/");
		assets.callback(key, "FAILED");
		worker.runOnce(request.requestId());
		String retryKey = assets.assets(request.requestId()).get(0).key();
		assertThat(retryKey).isNotEqualTo(key);
		doThrow(new IllegalStateException("delete interrupted")).doNothing().when(storage).deleteObject("stores/old");
		assets.callback(retryKey, "DONE");
		worker.runOnce(request.requestId());
		assertThat(storeKeys()).containsExactly("stores/user", retryKey);
		assertThat(requests.response(request.requestId()).cleanupPending()).isEqualTo(1);
		new ImageSyncWorker(jdbc, requests, assets, downloader, storage, references).runOnce(request.requestId());
		assertThat(requests.accept(request).status()).isEqualTo("COMPLETED");
		ImageSyncRequestDto empty = storeRequest(List.of(), true);
		requests.accept(empty);
		worker.runOnce(empty.requestId());
		assertThat(storeKeys()).containsExactly("stores/user");
	}

	@Test
	void partialStoreListPreservesUnobservedPhotosAndCompleteListCanDeleteThem() {
		jdbc.update(
			"INSERT INTO store_image_file(store_id,aws_key,source_url,processing_status) VALUES(1,'stores/old','https://ldb-phinf.pstatic.net/old','DONE')");
		ImageSyncRequestDto partial = storeRequest(List.of(SOURCE), false);
		requests.accept(partial);
		worker.runOnce(partial.requestId());
		String key = complete(partial);
		assertThat(storeKeys()).containsExactly("stores/old", key);
		ImageSyncRequestDto full = storeRequest(List.of(SOURCE), true);
		requests.accept(full);
		worker.runOnce(full.requestId());
		assertThat(storeKeys()).containsExactly(key);
		verify(storage, times(1)).putObject(anyString(), any(), any());
	}

	@Test
	void storeAndMenuWithSameNumericIdentityHaveIndependentHeadsAndParallelRequests() throws Exception {
		jdbc.update("INSERT INTO menu VALUES(1,1,'소금빵',null,null)");
		ImageSyncRequestDto store = storeRequest(List.of(SOURCE), true);
		ImageSyncRequestDto menu = new ImageSyncRequestDto(UUID.randomUUID(), 1, 1, "123", "소금빵", OffsetDateTime.now(),
			false, List.of(SOURCE));
		java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(4);
		try {
			List<Callable<Void>> calls = IntStream.range(0, 8).mapToObj(index -> (Callable<Void>)() -> {
				ImageSyncRequestDto target = index % 2 == 0 ? store : menu;
				requests.accept(target);
				worker.runOnce(target.requestId());
				return null;
			}).toList();
			for (java.util.concurrent.Future<Void> result : executor.invokeAll(calls)) {
				result.get();
			}
		} finally {
			executor.shutdownNow();
		}
		assertThat(requests.current(store)).isTrue();
		assertThat(requests.current(menu)).isTrue();
		verify(storage, times(2)).putObject(anyString(), any(), any());
		complete(store);
		complete(menu);
		assertThat(storeKeys()).hasSize(1);
		assertThat(keys()).hasSize(1);
	}

	@Test
	void storeStaleCallbacksAndChangedBaselineNeverOverwriteCurrentPhoto() {
		ImageSyncRequestDto first = storeRequest(List.of(SOURCE), true);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String stale = assets.assets(first.requestId()).get(0).key();
		ImageSyncRequestDto latest = storeRequest(List.of(SOURCE), true);
		requests.accept(latest);
		worker.runOnce(latest.requestId());
		String current = complete(latest);
		assets.callback(stale, "DONE");
		worker.runOnce(first.requestId());
		assertThat(storeKeys()).containsExactly(current);
		assertThat(requests.response(first.requestId()).status()).isEqualTo("SUPERSEDED");
		ImageSyncRequestDto concurrent = storeRequest(List.of(SOURCE), true);
		requests.accept(concurrent);
		jdbc.update("UPDATE store_image_file SET display_order=9 WHERE aws_key=?", current);
		worker.runOnce(concurrent.requestId());
		assertThat(requests.response(concurrent.requestId()).reason()).isEqualTo("IMAGE_BASELINE_CHANGED");
		assertThat(storeKeys()).containsExactly(current);
	}

	@Test
	void partialStoreListAtCapacityHoldsInsteadOfDeletingUnseenImages() {
		for (int index = 0; index < 5; index++) {
			jdbc.update(
				"INSERT INTO store_image_file(store_id,aws_key,source_url,processing_status) VALUES(1,?,?,'DONE')",
				"stores/old" + index, "https://ldb-phinf.pstatic.net/old" + index);
		}
		ImageSyncRequestDto request = storeRequest(List.of(SOURCE), false);
		requests.accept(request);
		worker.runOnce(request.requestId());
		complete(request);
		assertThat(storeKeys()).hasSize(5);
		assertThat(requests.response(request.requestId()).reason()).isEqualTo("STORE_IMAGE_LIMIT_WITH_PARTIAL_SOURCE");
	}

	@Test
	void reversedReusedAssetsUpdateOrderForMenuAndStore() {
		for (ImageSyncTarget target : ImageSyncTarget.values()) {
			List<String> urls = List.of(SOURCE, "https://ldb-phinf.pstatic.net/second");
			ImageSyncRequestDto first = target == ImageSyncTarget.STORE ? storeRequest(urls, true)
				: new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵", OffsetDateTime.now(), false, urls);
			requests.accept(first);
			worker.runOnce(first.requestId());
			assets.assets(first.requestId()).forEach(asset -> assets.callback(asset.key(), "DONE"));
			worker.runOnce(first.requestId());
			List<String> reversed = List.of(urls.get(1), urls.get(0));
			ImageSyncRequestDto second = target == ImageSyncTarget.STORE ? storeRequest(reversed, true)
				: new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵", OffsetDateTime.now(), false,
					reversed);
			requests.accept(second);
			worker.runOnce(second.requestId());
			assertThat(
				jdbc.queryForList("SELECT source_url FROM " + target.table() + " ORDER BY display_order", String.class))
				.isEqualTo(reversed);
		}
		verify(storage, times(4)).putObject(anyString(), any(), any());
	}

	@Test
	void explicitHttpsPortIsManagedForBothTargets() {
		for (ImageSyncTarget target : ImageSyncTarget.values()) {
			String key = target.folder() + "/port";
			jdbc.update(
				"INSERT INTO " + target.table() + "(" + target.column()
					+ ",aws_key,source_url,processing_status) VALUES(?,?,?,'DONE')",
				target == ImageSyncTarget.STORE ? 1 : 10, key, "https://ldb-phinf.pstatic.net:443/old");
			ImageSyncRequestDto request = target == ImageSyncTarget.STORE ? storeRequest(List.of(), true)
				: new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵", OffsetDateTime.now(), false,
					List.of());
			requests.accept(request);
			worker.runOnce(request.requestId());
			assertThat(jdbc.queryForObject("SELECT count(*) FROM " + target.table(), Integer.class)).isZero();
			verify(storage).deleteObject(key);
		}
	}

	@Test
	void changedReservedBytesAreHeldAndUnusedFilesAreCleanedForBothTargets() {
		for (ImageSyncTarget target : ImageSyncTarget.values()) {
			ImageSyncRequestDto request = target == ImageSyncTarget.STORE ? storeRequest(List.of(SOURCE), true)
				: request(false);
			requests.accept(request);
			when(downloader.download(SOURCE))
				.thenReturn(ImageDownloader.Result.success(new byte[] {1}, MimeType.IMAGE_JPEG));
			doThrow(new IllegalStateException("lost upload response")).when(storage).putObject(anyString(), any(),
				any());
			worker.runOnce(request.requestId());
			String key = assets.assets(request.requestId()).get(0).key();
			when(downloader.download(SOURCE))
				.thenReturn(ImageDownloader.Result.success(new byte[] {2}, MimeType.IMAGE_JPEG));
			worker.runOnce(request.requestId());
			assertThat(requests.response(request.requestId()).status()).isEqualTo("HELD");
			assertThat(requests.response(request.requestId()).reason()).isEqualTo("SOURCE_CHANGED_DURING_RETRY");
			worker.runOnce(request.requestId());
			assertThat(requests.response(request.requestId()).cleanupPending()).isZero();
			verify(storage).deleteObject(key);
		}
	}

	@Test
	void unsupportedGifNeverCreatesBrokenResizedReferences() {
		when(downloader.download(SOURCE))
			.thenReturn(ImageDownloader.Result.success(new byte[] {1}, MimeType.IMAGE_GIF));
		List<ImageSyncRequestDto> cases = List.of(request(false), storeRequest(List.of(SOURCE), true));
		for (ImageSyncRequestDto request : cases) {
			requests.accept(request);
			worker.runOnce(request.requestId());
			assertThat(requests.response(request.requestId()).status()).isEqualTo("HELD");
			assertThat(requests.response(request.requestId()).reason()).isEqualTo("IMAGE_FORMAT_UNSUPPORTED");
		}
		verify(storage, times(0)).putObject(anyString(), any(), any());
	}

	private ImageSyncRequestDto storeRequest(List<String> urls, boolean replaceMissing) {
		return new ImageSyncRequestDto(UUID.randomUUID(), 1, null, "123", null, OffsetDateTime.now(), false, urls,
			ImageSyncTarget.STORE, replaceMissing);
	}

	private List<String> storeKeys() {
		return jdbc.queryForList("SELECT aws_key FROM store_image_file ORDER BY id", String.class);
	}

	private void oldImage() {
		jdbc.update(
			"INSERT INTO menu_image_file(menu_id,aws_key,source_url,processing_status) VALUES(10,'menus/old','https://ldb-phinf.pstatic.net/old','DONE')");
	}

	@Test
	void eachRequestWaitsForItsOwnCleanupEvenIfTheKeyWasPreviouslyProtected() {
		ImageSyncRequestDto first = request(false);
		requests.accept(first);
		worker.runOnce(first.requestId());
		String key = complete(first);
		String hash = assets.assets(first.requestId()).get(0).hash();
		ImageSyncRequestDto second = request(false);
		requests.accept(second);
		assets.prepare(second, 0, hash, MimeType.IMAGE_JPEG);
		ImageSyncRequestDto third = request(false);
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

	private ImageSyncRequestDto request(boolean deleted) {
		return new ImageSyncRequestDto(UUID.randomUUID(), 1, 10, "123", "소금빵", OffsetDateTime.now(), deleted,
			deleted ? List.of() : List.of(SOURCE));
	}

	private String complete(ImageSyncRequestDto request) {
		String key = assets.assets(request.requestId()).get(0).key();
		assets.callback(key, "DONE");
		worker.runOnce(request.requestId());
		return key;
	}

	private List<String> keys() {
		return jdbc.queryForList("SELECT aws_key FROM menu_image_file ORDER BY id", String.class);
	}
}
