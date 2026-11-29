package sweetgirl.croissant.imagesync.repository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncTarget;
import sweetgirl.croissant.imagesync.exception.ImageSyncException;
import tools.jackson.databind.ObjectMapper;

@Repository
public class ImageSyncRepository {
	public record Dispatch(UUID requestId, long storeId, long generation) {
	}

	private static final String DUE = """
			next_attempt_at<=now() AND (status IN ('QUEUED','WAITING','RETRY','CLEANUP') OR EXISTS
				(SELECT 1 FROM menu_image_sync_cleanup c
				WHERE c.request_id=menu_image_sync_request.request_id AND c.status='PENDING'))
			""";
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transaction;
	private final ObjectMapper mapper;

	public ImageSyncRepository(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(manager);
		this.mapper = mapper;
	}

	public ImageSyncResponseDto accept(ImageSyncRequestDto request) {
		request.verify();
		return transaction.execute(status -> {
			lockTarget(request);
			List<String> previous = jdbc.queryForList(
				"SELECT payload::text FROM menu_image_sync_request WHERE request_id=?",
				String.class, request.requestId());
			if (!previous.isEmpty()) {
				if (!mapper.readTree(previous.get(0)).equals(mapper.readTree(mapper.writeValueAsString(request)))) {
					throw new ImageSyncException.Conflict("같은 요청 ID의 내용을 변경할 수 없습니다");
				}
				return response(request.requestId());
			}
			if (!targetMatches(request)) {
				throw new ImageSyncException.Conflict("현재 메뉴와 이미지 요청이 일치하지 않습니다");
			}
			List<OffsetDateTime> heads = jdbc.query(
				"SELECT observed_at FROM menu_image_sync_head WHERE target_type=? AND target_id=?",
				(row, index) -> row.getObject(1, OffsetDateTime.class), request.targetType().name(),
				request.targetId());
			boolean stale = !heads.isEmpty() && !request.observedAt().isAfter(heads.get(0));
			List<Map<String, Object>> baseline = managedImages(request);
			jdbc.update(
				"""
						INSERT INTO menu_image_sync_request
						(request_id,menu_id,store_id,observed_at,payload,status,reason,baseline,target_type)
						VALUES (?,?,?,?,CAST(? AS jsonb),?,?,CAST(? AS jsonb),?)
						""",
				request.requestId(), request.menuId(), request.storeId(), request.observedAt(),
				mapper.writeValueAsString(request), stale ? "SUPERSEDED" : "QUEUED", stale ? "STALE_OBSERVATION" : null,
				mapper.writeValueAsString(baseline), request.targetType().name());
			if (!stale) {
				jdbc.update(
					"""
							INSERT INTO menu_image_sync_head(target_type,target_id,menu_id,request_id,observed_at)
								VALUES (?,?,?,?,?)
							ON CONFLICT(target_type,target_id) DO UPDATE SET request_id=excluded.request_id,
							observed_at=excluded.observed_at,updated_at=now()
							""",
					request.targetType().name(), request.targetId(), request.menuId(), request.requestId(),
					request.observedAt());
			}
			return response(request.requestId());
		});
	}

	public void lockTarget(ImageSyncRequestDto request) {
		String table = request.targetType() == ImageSyncTarget.STORE ? "store" : "menu";
		jdbc.queryForObject("SELECT id FROM " + table + " WHERE id=? FOR UPDATE", Long.class, request.targetId());
	}

	public List<Map<String, Object>> managedImages(ImageSyncRequestDto request) {
		return jdbc.queryForList("SELECT id,aws_key,source_url,processing_status,display_order FROM "
			+ request.targetType().table() + " WHERE " + request.targetType().column() + "=? AND "
			+ "(source_url LIKE 'https://ldb-phinf.pstatic.net/%' OR source_url LIKE 'https://ldb-phinf.pstatic.net:443/%') ORDER BY id FOR UPDATE",
			request.targetId());
	}

	public boolean targetMatches(ImageSyncRequestDto request) {
		if (request.targetType() == ImageSyncTarget.STORE) {
			return Boolean.TRUE.equals(jdbc.queryForObject(
				"SELECT EXISTS(SELECT 1 FROM store WHERE id=? AND naver_place_id=? AND status='ACTIVE')",
				Boolean.class, request.storeId(), request.externalId()));
		}
		return Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT EXISTS(SELECT 1 FROM menu m JOIN store s ON s.id=m.store_id
						WHERE m.id=? AND m.store_id=? AND m.name=? AND m.created_by_member_id IS NULL
						AND (m.deleted_at IS NOT NULL)=? AND s.naver_place_id=? AND s.status='ACTIVE')
				""", Boolean.class, request.menuId(), request.storeId(), request.menuName(), request.deleted(),
			request.externalId()));
	}

	public boolean current(ImageSyncRequestDto request) {
		return Boolean.TRUE.equals(
			jdbc.queryForObject(
				"SELECT EXISTS(SELECT 1 FROM menu_image_sync_head "
					+ "WHERE target_type=? AND target_id=? AND request_id=?)",
				Boolean.class, request.targetType().name(), request.targetId(), request.requestId()));
	}

	public ImageSyncRequestDto request(UUID requestId) {
		return mapper
			.readValue(jdbc.queryForObject("SELECT payload::text FROM menu_image_sync_request WHERE request_id=?",
				String.class, requestId), ImageSyncRequestDto.class);
	}

	public ImageSyncResponseDto response(UUID requestId) {
		return jdbc.queryForObject(
			"""
					SELECT r.*,
							(SELECT count(*) FROM menu_image_sync_asset a
							WHERE a.request_id=r.request_id AND a.status<>'RETIRED') prepared,
							(SELECT count(*) FROM menu_image_sync_asset a
							WHERE a.request_id=r.request_id AND a.status='DONE') ready,
							(SELECT count(*) FROM menu_image_sync_cleanup c
							WHERE c.request_id=r.request_id AND c.status='PENDING') pending
					FROM menu_image_sync_request r WHERE request_id=?
					""",
			(row, index) -> new ImageSyncResponseDto(requestId, row.getObject("menu_id", Long.class),
				row.getString("status"),
				row.getString("reason"), row.getInt("prepared"), row.getInt("ready"), row.getInt("pending"),
				row.getLong("store_id"), ImageSyncTarget.valueOf(row.getString("target_type"))),
			requestId);
	}

	public List<UUID> due() {
		return jdbc.queryForList(
			"SELECT request_id FROM menu_image_sync_request WHERE " + DUE
				+ " ORDER BY next_attempt_at,created_at LIMIT 10",
			UUID.class);
	}

	public List<Dispatch> dispatchable() {
		return jdbc.query("SELECT request_id,store_id,dispatch_generation FROM menu_image_sync_request WHERE " + DUE
			+ """
					AND (published_generation IS DISTINCT FROM dispatch_generation
						OR dispatch_published_at < now() - interval '15 minutes')
					ORDER BY next_attempt_at,created_at LIMIT 10
					""",
			(row, index) -> new Dispatch(row.getObject(1, UUID.class), row.getLong(2), row.getLong(3)));
	}

	public void markDispatched(Dispatch dispatch) {
		// Kafka 응답을 기다리는 동안 콜백이 새 처리 차수를 만들었다면 그 차수는 발행 대상으로 남긴다.
		jdbc.update("""
				UPDATE menu_image_sync_request SET published_generation=?,dispatch_published_at=clock_timestamp()
				WHERE request_id=? AND dispatch_generation=?
				""", dispatch.generation(), dispatch.requestId(), dispatch.generation());
	}

	public boolean due(Dispatch dispatch) {
		return Boolean.TRUE.equals(jdbc.queryForObject(
			"SELECT EXISTS(SELECT 1 FROM menu_image_sync_request WHERE request_id=? AND store_id=? "
				+ "AND dispatch_generation=? AND " + DUE + ")",
			Boolean.class, dispatch.requestId(), dispatch.storeId(), dispatch.generation()));
	}

	public void state(UUID requestId, String status, String reason, int delaySeconds) {
		jdbc.update("""
				UPDATE menu_image_sync_request SET status=?,reason=?,attempts=attempts+1,
						dispatch_generation=dispatch_generation+1,
						next_attempt_at=now()+(? * interval '1 second'),updated_at=now() WHERE request_id=?
				""", status, reason, delaySeconds, requestId);
	}
}
