package sweetgirl.croissant.monthlyreport.admin.repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;

public interface MonthlyReportRunRepository extends JpaRepository<MonthlyReportRun, UUID> {
	Slice<MonthlyReportRun> findByYearMonthOrderByCreatedAtDescIdDesc(String month, Pageable pageable);

	Optional<MonthlyReportRun> findByYearMonthAndTargetMemberId(String month, Long targetMemberId);

	@Query("select r.id from MonthlyReportRun r where r.state in :states order by r.createdAt")
	List<UUID> findActive(@Param("states") Collection<MonthlyReportRun.State> states, Pageable pageable);

	@Modifying
	@Query(value = """
			INSERT INTO monthly_report_run (id, year_month, asset_version, target_member_id, state, created_at)
			VALUES (:id,
			:month, :version, :memberId, 'PREPARING', :now) ON CONFLICT DO NOTHING
			""", nativeQuery = true)
	int enqueue(@Param("id") UUID id, @Param("month") String month, @Param("version") String version,
			@Param("now") Instant now, @Param("memberId") Long memberId);

	@Query(value = "SELECT * FROM monthly_report_run WHERE id = :id FOR UPDATE SKIP LOCKED", nativeQuery = true)
	Optional<MonthlyReportRun> lock(@Param("id") UUID id);

	/** 다른 트랜잭션이 잡고 있으면 건너뛰지 않고 기다린다 — 배치 단계의 짧은 상태 전환용. */
	@Query(value = "SELECT * FROM monthly_report_run WHERE id = :id FOR UPDATE", nativeQuery = true)
	Optional<MonthlyReportRun> lockWaiting(@Param("id") UUID id);

	/**
	 * 생성 중인 작업의 회원 커서를 앞으로만 민다. 작업이 더 이상 생성 중이 아니면 0 을 돌려준다 —
	 * 청크가 끝날 때 한 문장으로 불러 작업 행을 잠그는 시간을 짧게 한다(어드민의 보류 · 승인이 그 사이에 막히지 않게).
	 */
	@Modifying(flushAutomatically = true)
	@Query(value = """
			UPDATE monthly_report_run SET after_member_id = GREATEST(after_member_id, :memberId)
			WHERE id = :id AND state = 'PREPARING'
			""", nativeQuery = true)
	int advancePreparingCursor(@Param("id") UUID id, @Param("memberId") long memberId);
}
