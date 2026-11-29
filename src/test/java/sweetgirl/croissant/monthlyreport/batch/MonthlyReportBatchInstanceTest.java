package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MonthlyReportBatchInstanceTest {
	private final MonthlyReportBatchInstance instance = new MonthlyReportBatchInstance("app-blue", "boot-2");

	@Test
	@DisplayName("같은 컨테이너의 다른 기동이 띄운 실행만 '내 이전 기동'이다")
	void onlySameHostWithDifferentBootIsMyPreviousLife() {
		assertThat(instance.isMyPreviousLife("app-blue", "boot-1")).isTrue();
		assertThat(instance.isMyPreviousLife("app-blue", "boot-2")).isFalse(); // 지금의 나
		assertThat(instance.isMyPreviousLife("app-green", "boot-1")).isFalse(); // 다른 서버 — 살아 있을 수 있다
	}

	@Test
	@DisplayName("누가 띄웠는지 적혀 있지 않은 실행은 판단하지 않는다")
	void executionWithoutOwnerIsNotJudged() {
		assertThat(instance.isMyPreviousLife(null, "boot-1")).isFalse();
		assertThat(instance.isMyPreviousLife("app-blue", null)).isFalse();
	}

	@Test
	@DisplayName("호스트 이름을 못 얻은 서버는 어떤 실행도 자기 것이라고 보지 않는다")
	void unknownHostNeverClaimsExecutions() {
		MonthlyReportBatchInstance unknown = new MonthlyReportBatchInstance("", "boot-2");

		assertThat(unknown.isMyPreviousLife("", "boot-1")).isFalse();
	}

	@Test
	@DisplayName("기동할 때마다 다른 기동 번호를 갖는다")
	void everyBootGetsItsOwnId() {
		assertThat(new MonthlyReportBatchInstance().boot()).isNotEqualTo(new MonthlyReportBatchInstance().boot());
	}
}
