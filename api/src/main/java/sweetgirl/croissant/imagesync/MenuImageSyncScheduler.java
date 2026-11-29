package sweetgirl.croissant.imagesync;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.imagesync.repository.MenuImageSyncRepository;
import sweetgirl.croissant.imagesync.service.MenuImageSyncWorker;

@Component
@Slf4j
@ConditionalOnProperty(name = "DATAOPS_IMAGE_SYNC_ENABLED", havingValue = "true")
public class MenuImageSyncScheduler {
	private final MenuImageSyncRepository repository;
	private final MenuImageSyncWorker worker;
	private final long pollMillis;
	private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> {
		Thread thread = new Thread(task, "menu-image-sync");
		thread.setDaemon(true);
		return thread;
	});

	public MenuImageSyncScheduler(MenuImageSyncRepository repository, MenuImageSyncWorker worker,
			@Value("${dataops.image-sync.poll-ms:5000}") long pollMillis) {
		if (pollMillis <= 0) {
			throw new IllegalArgumentException("이미지 처리 조회 간격은 양수여야 합니다");
		}
		this.repository = repository;
		this.worker = worker;
		this.pollMillis = pollMillis;
	}

	@PostConstruct
	public void start() {
		// v2의 일반 예약 작업 비활성화 설정과 독립적으로 실행한다.
		executor.scheduleWithFixedDelay(this::process, 0, pollMillis, TimeUnit.MILLISECONDS);
	}

	private void process() {
		try {
			repository.due().forEach(worker::runOnce);
		} catch (RuntimeException failure) {
			log.warn("메뉴 이미지 대기 작업 처리 실패 error={}", failure.getClass().getSimpleName());
		}
	}

	@PreDestroy
	public void close() {
		executor.shutdown();
		try {
			if (!executor.awaitTermination(15, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException interrupted) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}
}
