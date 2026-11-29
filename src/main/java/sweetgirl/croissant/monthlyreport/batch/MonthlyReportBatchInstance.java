package sweetgirl.croissant.monthlyreport.batch;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * 이 서버(컨테이너)와 이번 기동을 가리키는 이름표. Job 을 띄울 때 실행에 적어 둔다.
 *
 * <p>쓰임은 하나다 — "실행 중"으로 남은 실행이 <b>내 이전 기동</b>이 띄운 것인지 가리는 것. 같은 컨테이너에서 JVM 은
 * 하나뿐이라, 호스트가 같고 기동 번호가 다르면 그 실행을 돌리던 프로세스는 이미 죽었다. 기다릴 필요 없이 바로 정리할 수 있다.
 * 다른 호스트(배포로 겹쳐 떠 있는 다른 색)의 실행은 살아 있을 수 있으므로 이 판단을 쓰지 않는다.
 */
@Component
public class MonthlyReportBatchInstance {
	private final String host;
	private final String boot;

	public MonthlyReportBatchInstance() {
		this(resolveHost(), UUID.randomUUID().toString());
	}

	public MonthlyReportBatchInstance(String host, String boot) {
		this.host = host;
		this.boot = boot;
	}

	public String host() {
		return host;
	}

	public String boot() {
		return boot;
	}

	/** 그 실행은 이 컨테이너의 예전 기동이 띄웠는가(= 돌리던 프로세스가 이미 없다). */
	public boolean isMyPreviousLife(String executionHost, String executionBoot) {
		return executionHost != null && executionBoot != null && !host.isBlank() && host.equals(executionHost)
			&& !boot.equals(executionBoot);
	}

	private static String resolveHost() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException unknown) {
			// 이름을 못 얻으면 "내 이전 기동" 판단을 아예 쓰지 않는다(빈 이름은 어떤 실행과도 같다고 보지 않는다).
			return "";
		}
	}
}
