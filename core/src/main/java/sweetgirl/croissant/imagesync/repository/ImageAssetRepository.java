package sweetgirl.croissant.imagesync.repository;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import sweetgirl.croissant.common.enums.MimeType;
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import tools.jackson.databind.ObjectMapper;

@Repository
public class ImageAssetRepository {
	public record Asset(String key, int ordinal, String sourceUrl, String hash, String mimeType, String status) {
	}
	public record Cleanup(UUID requestId, String key, long revision) {
	}

	private final JdbcTemplate jdbc;
	private final TransactionTemplate transaction;
	private final ImageSyncRepository requests;
	private final ObjectMapper mapper;

	public ImageAssetRepository(JdbcTemplate jdbc, PlatformTransactionManager manager,
			ImageSyncRepository requests, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(manager);
		this.requests = requests;
		this.mapper = mapper;
	}

	public List<Asset> assets(UUID requestId) {
		return jdbc.query("""
				SELECT * FROM menu_image_sync_asset WHERE request_id=? AND status<>'RETIRED' ORDER BY ordinal
				""",
			(row, index) -> new Asset(row.getString("aws_key"), row.getInt("ordinal"), row.getString("source_url"),
				row.getString("content_hash"), row.getString("mime_type"), row.getString("status")),
			requestId);
	}

	public Asset prepare(ImageSyncRequestDto request, int ordinal, String hash, MimeType mimeType) {
		return transaction.execute(status -> {
			requests.lockTarget(request);
			if (!requests.current(request) || !requests.targetMatches(request)) {
				throw new IllegalStateException("STALE_TARGET");
			}
			Optional<Asset> previous = assets(request.requestId()).stream().filter(asset -> asset.ordinal() == ordinal)
				.findFirst();
			if (previous.isPresent() && !"FAILED".equals(previous.get().status())) {
				if (!previous.get().hash().equals(hash)) {
					throw new ImageSyncException.SourceChanged();
				}
				return previous.get();
			}
			previous.ifPresent(asset -> retire(request.requestId(), asset.key()));
			List<String> reusable = jdbc.queryForList("SELECT a.aws_key FROM menu_image_sync_asset a JOIN "
				+ request.targetType().table() + " f ON f.aws_key=a.aws_key WHERE f."
				+ request.targetType().column() + "=? AND f.source_url=? AND f.processing_status='DONE'"
				+ " AND a.content_hash=? AND a.status='DONE' LIMIT 1", String.class,
				request.targetId(), request.sourceUrls().get(ordinal), hash);
			String key = reusable.isEmpty() ? request.targetType().folder() + "/" + request.targetId()
				+ "/dataops/" + UUID.randomUUID() : reusable.get(0);
			String state = reusable.isEmpty() ? "PREPARED" : "DONE";
			jdbc.update(
				"""
						INSERT INTO menu_image_sync_asset
						(aws_key,request_id,ordinal,source_url,content_hash,mime_type,status)
						VALUES (?,?,?,?,?,?,?)
						""",
				key, request.requestId(), ordinal, request.sourceUrls().get(ordinal), hash, mimeType.name(), state);
			return new Asset(key, ordinal, request.sourceUrls().get(ordinal), hash, mimeType.name(), state);
		});
	}

	public void uploaded(UUID requestId, String key) {
		jdbc.update("""
				UPDATE menu_image_sync_asset SET status='UPLOADED',updated_at=now()
				WHERE request_id=? AND aws_key=? AND status='PREPARED'
				""", requestId, key);
	}

	public void expireWaiting(UUID requestId, String key) {
		jdbc.update("""
				UPDATE menu_image_sync_asset SET status='FAILED',updated_at=now()
				WHERE request_id=? AND aws_key=? AND status='UPLOADED' AND updated_at<now()-interval '10 minutes'
				""", requestId, key);
	}

	public boolean callback(String key, String state) {
		if (!List.of("DONE", "FAILED").contains(state)) {
			throw new IllegalArgumentException("지원하지 않는 이미지 처리 결과입니다");
		}
		return Boolean.TRUE.equals(transaction.execute(status -> {
			List<UUID> owners = jdbc.queryForList("SELECT request_id FROM menu_image_sync_asset WHERE aws_key=?",
				UUID.class, key);
			boolean cleanupExists = Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS(SELECT 1 FROM menu_image_sync_cleanup WHERE aws_key=?)", Boolean.class, key));
			if (owners.isEmpty() && !cleanupExists) {
				return false;
			}
			jdbc.update("""
					UPDATE menu_image_sync_asset SET status=?,updated_at=now()
					WHERE aws_key=? AND status IN ('PREPARED','UPLOADED','FAILED')
					""", state, key);
			// 처리 완료 후 도착한 중복 콜백도 파일을 다시 만들 수 있어 정리를 다시 예약한다.
			jdbc.update(
				"UPDATE menu_image_sync_cleanup SET status='PENDING',revision=revision+1,updated_at=now() "
					+ "WHERE aws_key=?",
				key);
			jdbc.update(
				"UPDATE menu_image_sync_request SET next_attempt_at=now(),dispatch_generation=dispatch_generation+1 "
					+ "WHERE request_id IN "
					+ "(SELECT request_id FROM menu_image_sync_asset WHERE aws_key=?)",
				key);
			jdbc.update(
				"UPDATE menu_image_sync_request SET next_attempt_at=now(),dispatch_generation=dispatch_generation+1 "
					+ "WHERE request_id IN "
					+ "(SELECT request_id FROM menu_image_sync_cleanup WHERE aws_key=?)",
				key);
			return true;
		}));
	}

	public void finish(ImageSyncRequestDto request) {
		transaction.executeWithoutResult(status -> {
			requests.lockTarget(request);
			if (!requests.current(request) || !requests.targetMatches(request)) {
				assets(request.requestId()).forEach(asset -> retire(request.requestId(), asset.key()));
				requests.state(request.requestId(), "SUPERSEDED", "STALE_TARGET", 0);
				return;
			}
			List<Asset> prepared = assets(request.requestId());
			if (prepared.size() != request.sourceUrls().size()
				|| prepared.stream().anyMatch(asset -> !"DONE".equals(asset.status()))) {
				throw new IllegalStateException("IMAGES_NOT_READY");
			}
			String baseline = jdbc.queryForObject(
				"SELECT baseline::text FROM menu_image_sync_request WHERE request_id=?", String.class,
				request.requestId());
			List<Map<String, Object>> current = requests.managedImages(request);
			if (!mapper.readTree(baseline).equals(mapper.readTree(mapper.writeValueAsString(current)))) {
				prepared.forEach(asset -> retire(request.requestId(), asset.key()));
				requests.state(request.requestId(), "HELD", "IMAGE_BASELINE_CHANGED", 0);
				return;
			}
			List<String> desired = prepared.stream().map(Asset::key).toList();
			List<Map<String, Object>> retained = current.stream().filter(old -> !request.replaceMissing()
				&& !request.sourceUrls().contains(Objects.toString(old.get("source_url"))))
				.sorted(java.util.Comparator.comparingInt(
					old -> old.get("display_order") instanceof Number order ? order.intValue() : Integer.MAX_VALUE))
				.toList();
			if (retained.size() + desired.size() > request.targetType().limit()) {
				hold(request, "STORE_IMAGE_LIMIT_WITH_PARTIAL_SOURCE");
				return;
			}
			for (Map<String, Object> old : current) {
				String key = Objects.toString(old.get("aws_key"));
				if (!desired.contains(key) && !retained.contains(old)) {
					jdbc.update("DELETE FROM " + request.targetType().table() + " WHERE id=? AND "
						+ request.targetType().column() + "=? AND aws_key=?", old.get("id"), request.targetId(), key);
					cleanup(request.requestId(), key);
				}
			}
			for (Asset asset : prepared) {
				saveImage(request, asset);
			}
			for (int index = 0; index < retained.size(); index++) {
				jdbc.update(
					"UPDATE " + request.targetType().table() + " SET display_order=?,updated_at=now() WHERE id=?",
					prepared.size() + index, retained.get(index).get("id"));
			}
			requests.state(request.requestId(), "CLEANUP", null, 0);
		});
	}

	private void saveImage(ImageSyncRequestDto request, Asset asset) {
		String table = request.targetType().table();
		String column = request.targetType().column();
		jdbc.update(
			"INSERT INTO " + table + " (" + column
				+ ",name,mime_type,aws_key,source_url,display_order,processing_status,"
				+ "resized_key_320,resized_key_640,resized_key_1024,created_at,updated_at)"
				+ " SELECT ?,?,?,?,?,?,'DONE',?,?,?,now(),now() WHERE NOT EXISTS(SELECT 1 FROM " + table + " WHERE "
				+ column + "=? AND aws_key=?)",
			request.targetId(), asset.key().substring(asset.key().lastIndexOf('/') + 1), asset.mimeType(), asset.key(),
			asset.sourceUrl(), asset.ordinal(), "resized/320/" + asset.key(), "resized/640/" + asset.key(),
			"resized/1024/" + asset.key(), request.targetId(), asset.key());
		jdbc.update("UPDATE " + table + " SET display_order=?,updated_at=now() WHERE " + column + "=? AND aws_key=?",
			asset.ordinal(), request.targetId(), asset.key());
	}

	public void hold(ImageSyncRequestDto request, String reason) {
		transaction.executeWithoutResult(status -> {
			requests.lockTarget(request);
			assets(request.requestId()).forEach(asset -> retire(request.requestId(), asset.key()));
			requests.state(request.requestId(), "HELD", reason, 0);
		});
	}

	public void retire(UUID requestId, String key) {
		jdbc.update(
			"UPDATE menu_image_sync_asset SET status='RETIRED',updated_at=now() WHERE request_id=? AND aws_key=?",
			requestId, key);
		cleanup(requestId, key);
	}

	private void cleanup(UUID requestId, String key) {
		jdbc.update(
			"""
					INSERT INTO menu_image_sync_cleanup(aws_key,request_id) VALUES (?,?)
					ON CONFLICT(request_id,aws_key) DO UPDATE SET status='PENDING',
					revision=menu_image_sync_cleanup.revision+1,updated_at=now()
					""",
			key, requestId);
	}

	public List<Cleanup> pendingCleanup(UUID requestId) {
		return jdbc.query(
			"SELECT aws_key,revision FROM menu_image_sync_cleanup WHERE request_id=? AND status='PENDING'",
			(row, index) -> new Cleanup(requestId, row.getString(1), row.getLong(2)), requestId);
	}

	public void cleaned(Cleanup cleanup, boolean referenced) {
		jdbc.update(
			"UPDATE menu_image_sync_cleanup SET status=?,attempts=attempts+1,updated_at=now() "
				+ "WHERE request_id=? AND aws_key=? AND revision=?",
			referenced ? "REFERENCED" : "DELETED", cleanup.requestId(), cleanup.key(), cleanup.revision());
	}

	public boolean directlyReferenced(String key) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
			"""
					SELECT EXISTS(SELECT 1 FROM menu_image_file WHERE aws_key=?)
						OR EXISTS(SELECT 1 FROM store_image_file WHERE aws_key=?)
						OR EXISTS(SELECT 1 FROM bread_record_photo WHERE aws_key=?)
						OR EXISTS(SELECT 1 FROM menu_image_sync_asset a
						JOIN menu_image_sync_request r ON r.request_id=a.request_id
							WHERE a.aws_key=? AND a.status<>'RETIRED' AND r.status IN ('QUEUED','WAITING','RETRY'))
					""",
			Boolean.class, key, key, key, key));
	}
}
