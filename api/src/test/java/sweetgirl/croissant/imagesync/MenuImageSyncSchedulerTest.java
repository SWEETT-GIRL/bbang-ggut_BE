package sweetgirl.croissant.imagesync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import sweetgirl.croissant.config.SchedulerConfig;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.service.ImageSyncWorker;

class MenuImageSyncSchedulerTest {
	private final ImageSyncRepository repository = mock(ImageSyncRepository.class);
	private final ImageSyncWorker worker = mock(ImageSyncWorker.class);
	private final ApplicationContextRunner context = new ApplicationContextRunner()
		.withUserConfiguration(MenuImageSyncScheduler.class, SchedulerConfig.class)
		.withBean(ImageSyncRepository.class, () -> repository)
		.withBean(ImageSyncWorker.class, () -> worker)
		.withPropertyValues("app.scheduling.enabled=false", "dataops.image-sync.poll-ms=10");

	@Test
	void imagesRunIndependentlyWhileV2ScheduledJobsStayDisabled() {
		UUID request = UUID.randomUUID();
		when(repository.due()).thenReturn(List.of(request));
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch repeated = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		doAnswer(invocation -> {
			if (calls.incrementAndGet() == 1) {
				started.countDown();
				release.await(5, TimeUnit.SECONDS);
			} else {
				repeated.countDown();
			}
			return null;
		}).when(worker).runOnce(request);
		context.withPropertyValues("dataops.image-sync.worker.enabled=true").run(result -> {
			try {
				assertThat(result).hasNotFailed();
				assertThat(result).doesNotHaveBean(SchedulerConfig.class);
				assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
				verify(repository, times(1)).due();
			} finally {
				release.countDown();
			}
			assertThat(repeated.await(5, TimeUnit.SECONDS)).isTrue();
		});
	}

	@Test
	void disabledImageSyncDoesNotStartAWorker() {
		context.withPropertyValues("DATAOPS_IMAGE_SYNC_ENABLED=true", "dataops.image-sync.worker.enabled=false")
			.run(result -> {
				assertThat(result).doesNotHaveBean(MenuImageSyncScheduler.class);
				verifyNoInteractions(repository, worker);
			});
	}

	@Test
	void kafkaTransportDoesNotAlsoStartTheDatabaseWorker() {
		context.withPropertyValues("dataops.image-sync.worker.enabled=true", "dataops.image-sync.transport=kafka")
			.run(result -> {
				assertThat(result).doesNotHaveBean(MenuImageSyncScheduler.class);
				verifyNoInteractions(repository, worker);
			});
	}
}
