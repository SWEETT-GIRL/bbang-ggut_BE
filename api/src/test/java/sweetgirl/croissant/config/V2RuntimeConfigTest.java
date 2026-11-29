package sweetgirl.croissant.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import sweetgirl.croissant.admin.bulkimport.loader.DongListLoader;
import sweetgirl.croissant.admin.bulkimport.service.BulkImportOrchestrator;
import sweetgirl.croissant.admin.bulkimport.service.BulkImportProgressService;
import sweetgirl.croissant.admin.bulkimport.service.DongImporter;
import sweetgirl.croissant.breadranking.repository.BreadCategoryRepository;
import sweetgirl.croissant.breadranking.service.BreadCategorySeeder;
import sweetgirl.croissant.external.aws.config.AwsProperties;
import sweetgirl.croissant.external.slack.client.SlackWebhookClient;
import sweetgirl.croissant.external.slack.config.SlackProperties;
import sweetgirl.croissant.global.alert.SlackServerErrorAlerter;

class V2RuntimeConfigTest {

	private final ApplicationContextRunner context = new ApplicationContextRunner()
		.withUserConfiguration(SchedulerConfig.class, BreadCategorySeeder.class)
		.withBean(BreadCategoryRepository.class, () -> mock(BreadCategoryRepository.class));

	@Test
	@DisplayName("기존 프로필은 설정을 추가하지 않아도 스케줄러와 기본 목록 시더를 유지한다")
	void existingProfilesKeepDefaults() {
		context.run(result -> {
			assertThat(result).hasSingleBean(SchedulerConfig.class);
			assertThat(result).hasSingleBean(BreadCategorySeeder.class);
		});
	}

	@Test
	@DisplayName("v2 프로필은 마이그레이션만 직접 돌리고 스케줄러·시더·데이터 보정은 막는다")
	void v2DisablesAutomaticWriters() throws IOException {
		Properties properties = new Properties();
		try (var input = new ClassPathResource("application-v2.properties").getInputStream()) {
			properties.load(input);
		}
		assertThat(properties.getProperty("spring.flyway.enabled")).isEqualTo("true");
		assertThat(properties.getProperty("monthly-report.auto-preparation.enabled")).isEqualTo("false");
		assertThat(properties.getProperty("spring.jpa.hibernate.ddl-auto")).isEqualTo("validate");
		context.withPropertyValues(
			"app.scheduling.enabled=" + properties.getProperty("app.scheduling.enabled"),
			"app.startup-data-maintenance.enabled=" + properties.getProperty("app.startup-data-maintenance.enabled"))
			.run(result -> {
				assertThat(result).doesNotHaveBean(SchedulerConfig.class);
				assertThat(result).doesNotHaveBean(BreadCategorySeeder.class);
			});

		BulkImportProgressService progress = mock(BulkImportProgressService.class);
		BulkImportOrchestrator orchestrator = new BulkImportOrchestrator(
			mock(DongListLoader.class), progress, mock(DongImporter.class));
		ReflectionTestUtils.setField(orchestrator, "startupDataMaintenanceEnabled", false);
		orchestrator.recoverStaleOnStartup(null);
		verify(progress, never()).recoverStaleInProgress();
	}

	@Test
	@DisplayName("v2 장애 알림은 기본 비활성이며 전용 환경변수로만 활성화한다")
	void serverErrorAlertsCanBeEnabledIndependently() throws IOException {
		Properties properties = new Properties();
		try (var input = new ClassPathResource("application-v2.properties").getInputStream()) {
			properties.load(input);
		}
		ApplicationContextRunner alerts = new ApplicationContextRunner()
			.withInitializer(application -> application.getBeanFactory()
				.setConversionService(ApplicationConversionService.getSharedInstance()))
			.withUserConfiguration(SlackServerErrorAlerter.class)
			.withBean(SlackWebhookClient.class, () -> mock(SlackWebhookClient.class))
			.withBean(SlackProperties.class, SlackProperties::new)
			.withBean("logExecutor", Executor.class, () -> Runnable::run)
			.withPropertyValues(
				"ops.alert.server-error.enabled=" + properties.getProperty("ops.alert.server-error.enabled"),
				"slack.notification.enabled=" + properties.getProperty("slack.notification.enabled"));
		alerts.run(result -> assertThat(result).doesNotHaveBean(SlackServerErrorAlerter.class));
		alerts.withPropertyValues("OPS_SERVER_ERROR_ALERT_ENABLED=true")
			.run(result -> assertThat(result).hasSingleBean(SlackServerErrorAlerter.class));
	}

	@Test
	@DisplayName("v2의 선택적 S3 자격 환경변수를 실제 설정 이름에 연결한다")
	void optionalS3CredentialsBindFromRuntimeEnvironment() throws IOException {
		Properties properties = new Properties();
		try (InputStream input = new ClassPathResource("application-v2.properties").getInputStream()) {
			properties.load(input);
		}
		MockEnvironment environment = new MockEnvironment();
		environment.getPropertySources().addLast(new PropertiesPropertySource("v2", properties));
		AwsProperties defaults = Binder.get(environment).bind("aws", Bindable.of(AwsProperties.class)).get();
		assertThat(defaults.getCredentials().getAccessKey()).isEmpty();
		assertThat(defaults.getCredentials().getSecretKey()).isEmpty();
		environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("runtime", Map.of(
			"AWS_CREDENTIALS_ACCESS_KEY", "local-test-access",
			"AWS_CREDENTIALS_SECRET_KEY", "local-test-secret")));
		AwsProperties configured = Binder.get(environment).bind("aws", Bindable.of(AwsProperties.class)).get();
		assertThat(configured.getCredentials().getAccessKey()).isEqualTo("local-test-access");
		assertThat(configured.getCredentials().getSecretKey()).isEqualTo("local-test-secret");
	}

	@Test
	@DisplayName("기존 프로필의 시작 시 미완료 작업 복구를 유지한다")
	void existingStartupRecoveryIsUnchanged() {
		BulkImportProgressService progress = mock(BulkImportProgressService.class);
		BulkImportOrchestrator orchestrator = new BulkImportOrchestrator(
			mock(DongListLoader.class), progress, mock(DongImporter.class));
		orchestrator.recoverStaleOnStartup(null);
		verify(progress).recoverStaleInProgress();
	}
}
