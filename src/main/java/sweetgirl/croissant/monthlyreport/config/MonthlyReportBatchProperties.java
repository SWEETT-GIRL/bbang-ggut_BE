package sweetgirl.croissant.monthlyreport.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;

/** 월간 빵일지를 Spring Batch Job 으로 돌릴지와 그 크기. 단계별로 켠다 — 꺼진 단계는 기존 폴링 워커가 처리한다. */
@Getter
@Setter
@Component
@Validated
@ConfigurationProperties(prefix = "monthly-report.batch")
public class MonthlyReportBatchProperties {
	/** 초안 생성을 Job 으로 돌린다 */
	private boolean prepareEnabled = false;
	/**
	 * 한 트랜잭션에 묶는 회원 수. 크면 빨라지지만 같은 서버의 API 가 느려지고, 중단됐을 때 다시 하는 양도 는다.
	 * 종료 대기(20초) 안에 한 묶음이 끝나야 배포 때 깨끗이 멈춘다.
	 */
	@Min(1)
	@Max(500)
	private int prepareChunkSize = 20;
	/** 발행을 Job 으로 돌린다 */
	private boolean publishEnabled = false;
	/** 발행 한 묶음의 회원 수. 발행 자체는 회원마다 따로 커밋하므로, 이 값은 초안 상태를 묶어 저장하는 단위다 */
	@Min(1)
	@Max(500)
	private int publishChunkSize = 20;
	/**
	 * <b>다른 서버</b>가 띄운 "실행 중" 실행이 이만큼 갱신되지 않으면 죽은 것으로 보고 정리한 뒤 이어서 돌린다.
	 * 이 서버의 예전 기동이 띄운 실행은 이 값을 기다리지 않고 바로 정리한다.
	 *
	 * <p>묶음이 커밋될 때마다 갱신되지만 원천 확인 단계는 빠진 날을 채우느라 몇 분씩 갱신 없이 돌 수 있다 —
	 * 짧게 잡으면 살아 있는 실행을 죽은 것으로 오인해 같은 작업이 두 번 돈다.
	 */
	@NotNull
	private Duration staleAfter = Duration.ofMinutes(3);
}
