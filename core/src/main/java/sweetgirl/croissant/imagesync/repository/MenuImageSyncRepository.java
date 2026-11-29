package sweetgirl.croissant.imagesync.repository;

import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import tools.jackson.databind.ObjectMapper;

@Repository
public class MenuImageSyncRepository {
	private final JdbcTemplate jdbc;
	private final TransactionTemplate transaction;
	private final ObjectMapper mapper;

	public MenuImageSyncRepository(JdbcTemplate jdbc, PlatformTransactionManager manager, ObjectMapper mapper) {
		this.jdbc = jdbc;
		this.transaction = new TransactionTemplate(manager);
		this.mapper = mapper;
	}

	public MenuImageSyncResponse accept(MenuImageSyncRequest request) {
		request.verify();
		return transaction.execute(status -> {
			lockMenu(request.menuId());
			List<String> previous = jdbc.queryForList(
				"SELECT payload::text FROM menu_image_sync_request WHERE request_id=?",
				String.class, request.requestId());
			if (!previous.isEmpty()) {
				if (!mapper.readTree(previous.get(0)).equals(mapper.readTree(mapper.writeValueAsString(request)))) {
					throw new IllegalArgumentException("같은 요청 ID의 내용을 변경할 수 없습니다");
				}
				return response(request.requestId());
			}
			if (!targetMatches(request)) {
				throw new IllegalArgumentException("현재 메뉴와 이미지 요청이 일치하지 않습니다");
			}
			List<OffsetDateTime> heads = jdbc.query("SELECT observed_at FROM menu_image_sync_head WHERE menu_id=?",
				(row, index) -> row.getObject(1, OffsetDateTime.class), request.menuId());
			boolean stale = !heads.isEmpty() && !request.observedAt().isAfter(heads.get(0));
			List<Map<String, Object>> baseline = jdbc.queryForList("""
					SELECT id,aws_key,source_url,processing_status FROM menu_image_file
					WHERE menu_id=? AND source_url LIKE 'https://ldb-phinf.pstatic.net/%' ORDER BY id
					""", request.menuId());
			jdbc.update(
				"""
						INSERT INTO menu_image_sync_request
						(request_id,menu_id,store_id,observed_at,payload,status,reason,baseline)
						VALUES (?,?,?,?,CAST(? AS jsonb),?,?,CAST(? AS jsonb))
						""",
				request.requestId(), request.menuId(), request.storeId(), request.observedAt(),
				mapper.writeValueAsString(request), stale ? "SUPERSEDED" : "QUEUED", stale ? "STALE_OBSERVATION" : null,
				mapper.writeValueAsString(baseline));
			if (!stale) {
				jdbc.update("""
						INSERT INTO menu_image_sync_head(menu_id,request_id,observed_at) VALUES (?,?,?)
						ON CONFLICT(menu_id) DO UPDATE SET request_id=excluded.request_id,
						observed_at=excluded.observed_at,updated_at=now()
						""", request.menuId(), request.requestId(), request.observedAt());
			}
			return response(request.requestId());
		});
	}

	public void lockMenu(long menuId) {
		jdbc.queryForObject("SELECT id FROM menu WHERE id=? FOR UPDATE", Long.class, menuId);
	}

	public boolean targetMatches(MenuImageSyncRequest request) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
				SELECT EXISTS(SELECT 1 FROM menu m JOIN store s ON s.id=m.store_id
						WHERE m.id=? AND m.store_id=? AND m.name=? AND m.created_by_member_id IS NULL
						AND (m.deleted_at IS NOT NULL)=? AND s.naver_place_id=? AND s.status='ACTIVE')
				""", Boolean.class, request.menuId(), request.storeId(), request.menuName(), request.deleted(),
			request.externalId()));
	}

	public boolean current(MenuImageSyncRequest request) {
		return Boolean.TRUE.equals(
			jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM menu_image_sync_head WHERE menu_id=? AND request_id=?)",
				Boolean.class, request.menuId(), request.requestId()));
	}

	public MenuImageSyncRequest request(UUID requestId) {
		return mapper
			.readValue(jdbc.queryForObject("SELECT payload::text FROM menu_image_sync_request WHERE request_id=?",
				String.class, requestId), MenuImageSyncRequest.class);
	}

	public MenuImageSyncResponse response(UUID requestId) {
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
			(row, index) -> new MenuImageSyncResponse(requestId, row.getLong("menu_id"), row.getString("status"),
				row.getString("reason"), row.getInt("prepared"), row.getInt("ready"), row.getInt("pending")),
			requestId);
	}

	public List<UUID> due() {
		return jdbc.queryForList(
			"""
					SELECT request_id FROM menu_image_sync_request WHERE next_attempt_at<=now()
					AND (status IN ('QUEUED','WAITING','RETRY','CLEANUP') OR EXISTS
							(SELECT 1 FROM menu_image_sync_cleanup c
							WHERE c.request_id=menu_image_sync_request.request_id AND c.status='PENDING'))
					ORDER BY next_attempt_at,created_at LIMIT 10
					""",
			UUID.class);
	}

	public void state(UUID requestId, String status, String reason, int delaySeconds) {
		jdbc.update("""
				UPDATE menu_image_sync_request SET status=?,reason=?,attempts=attempts+1,
						next_attempt_at=now()+(? * interval '1 second'),updated_at=now() WHERE request_id=?
				""", status, reason, delaySeconds, requestId);
	}
}
