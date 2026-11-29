package sweetgirl.croissant.imagesync.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.external.aws.repository.S3KeyReferenceJdbcRepository;
import sweetgirl.croissant.external.aws.util.ImageDownloader;
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import sweetgirl.croissant.imagesync.repository.ImageAssetRepository;
import sweetgirl.croissant.imagesync.repository.ImageAssetRepository.Asset;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository.Dispatch;

@Slf4j
@Service
@RequiredArgsConstructor
public class ImageSyncWorker {
	private final JdbcTemplate jdbc;
	private final ImageSyncRepository requests;
	private final ImageAssetRepository assets;
	private final ImageDownloader downloader;
	private final S3Service storage;
	private final S3KeyReferenceJdbcRepository references;

	public void runOnce(UUID requestId) {
		runLocked(requestId, () -> true);
	}

	// false는 잠금 경합을 뜻한다. 오래된 처리 차수는 건너뛴다.
	public boolean runDispatched(Dispatch dispatch) {
		return runLocked(dispatch.requestId(), () -> requests.due(dispatch));
	}

	private boolean runLocked(UUID requestId, BooleanSupplier eligible) {
		// 프로세스 종료 시 자동 해제된다. 업로드 중 DB 트랜잭션은 유지하지 않는다.
		return Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>)connection -> {
			long lockId = requestId.getMostSignificantBits() ^ requestId.getLeastSignificantBits();
			try (PreparedStatement lock = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
				lock.setLong(1, lockId);
				try (ResultSet result = lock.executeQuery()) {
					result.next();
					if (!result.getBoolean(1)) {
						return false;
					}
				}
			}
			try {
				if (eligible.getAsBoolean()) {
					processWithRetry(requestId);
				}
			} finally {
				try (PreparedStatement unlock = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
					unlock.setLong(1, lockId);
					unlock.execute();
				}
			}
			return true;
		}));
	}

	private void processWithRetry(UUID requestId) {
		try {
			process(requestId);
		} catch (ImageSyncException.PermanentFailure changed) {
			assets.hold(requests.request(requestId), changed.getMessage());
		} catch (RuntimeException failure) {
			ImageSyncResponseDto current = requests.response(requestId);
			String state = List.of("CLEANUP", "COMPLETED", "SUPERSEDED", "HELD").contains(current.status())
				? current.status() : "RETRY";
			requests.state(requestId, state,
				List.of("HELD", "SUPERSEDED").contains(state) ? current.reason() : "PROCESSING_RETRY", 60);
			log.warn("이미지 재시도 예약 requestId={}", requestId, failure);
		}
	}

	private void process(UUID requestId) {
		ImageSyncRequestDto request = requests.request(requestId);
		ImageSyncResponseDto progress = requests.response(requestId);
		if (List.of("CLEANUP", "COMPLETED", "SUPERSEDED", "HELD").contains(progress.status())) {
			cleanup(requestId);
			return;
		}
		if (!requests.current(request) || !requests.targetMatches(request)) {
			assets.finish(request);
			cleanup(requestId);
			return;
		}
		for (int ordinal = 0; ordinal < request.sourceUrls().size(); ordinal++) {
			prepare(request, ordinal);
		}
		List<Asset> prepared = assets.assets(requestId);
		if (prepared.stream().anyMatch(asset -> !"DONE".equals(asset.status()))) {
			requests.state(requestId, "WAITING", "LAMBDA_PENDING", 5);
			return;
		}
		assets.finish(request);
		cleanup(requestId);
	}

	private void prepare(ImageSyncRequestDto request, int ordinal) {
		Optional<Asset> existing = assets.assets(request.requestId()).stream()
			.filter(asset -> asset.ordinal() == ordinal).findFirst();
		if (existing.isPresent() && List.of("DONE", "UPLOADED").contains(existing.get().status())) {
			assets.expireWaiting(request.requestId(), existing.get().key());
			return;
		}
		ImageDownloader.Result downloaded = downloader.download(request.sourceUrls().get(ordinal));
		if (!downloaded.isSuccess()) {
			throw new IllegalStateException("IMAGE_DOWNLOAD_FAILED");
		}
		if (downloaded.mimeType() == sweetgirl.croissant.common.enums.MimeType.IMAGE_GIF) {
			throw new ImageSyncException.PermanentFailure("IMAGE_FORMAT_UNSUPPORTED");
		}
		Asset prepared = assets.prepare(request, ordinal, digest(downloaded.bytes()), downloaded.mimeType());
		if (!"DONE".equals(prepared.status())) {
			storage.putObject(prepared.key(), downloaded.bytes(), downloaded.mimeType());
			assets.uploaded(request.requestId(), prepared.key());
		}
	}

	private void cleanup(UUID requestId) {
		for (ImageAssetRepository.Cleanup cleanup : assets.pendingCleanup(requestId)) {
			String key = cleanup.key();
			List<String> protectedKeys = references.findProtectedKeys();
			List<String> family = List.of(key, "resized/320/" + key, "resized/640/" + key, "resized/1024/" + key);
			if (assets.directlyReferenced(key) || family.stream().anyMatch(protectedKeys::contains)) {
				assets.cleaned(cleanup, true);
				continue;
			}
			for (String objectKey : family) {
				storage.deleteObject(objectKey);
			}
			assets.cleaned(cleanup, false);
		}
		if ("CLEANUP".equals(requests.response(requestId).status()) && assets.pendingCleanup(requestId).isEmpty()) {
			requests.state(requestId, "COMPLETED", null, 0);
		}
	}

	private static String digest(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}
}
