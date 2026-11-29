package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.MONTH;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.PAYLOAD;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.SliceImpl;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.persistence.EntityManagerFactory;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportPreparation;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareStateService;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportSourceHistoryRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportGenerationService.Prepared;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportIngestRecoveryService;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPayloadCodec;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 초안 생성 Job 을 실제 PostgreSQL 에서 돌린다. 메모리 대역으로는 볼 수 없는 것을 본다 —
 * 한 묶음의 초안 저장과 커서 전진이 정말 함께 커밋되고 함께 되돌려지는가, jsonb 초안이 실제로 저장되는가.
 *
 * <p>전용 PostgreSQL 의 임의 이름 스키마에서만 돈다. 운영 · 개발 스키마는 건드리지 않는다.
 */
@Tag("lab")
@EnabledIfEnvironmentVariable(named = "MONTHLY_REPORT_TEST_JDBC_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MonthlyReportPrepareJobLabTest {
	private final String schema = "monthly_batch_" + UUID.randomUUID().toString().replace("-", "");
	private final MonthlyReportPreparation preparation = mock(MonthlyReportPreparation.class);
	private final MonthlyReportTargetReader targets = mock(MonthlyReportTargetReader.class);
	private final MonthlyReportSourceHistoryRepository history = mock(MonthlyReportSourceHistoryRepository.class);
	private final MonthlyReportIngestRecoveryService recovery = mock(MonthlyReportIngestRecoveryService.class);
	private final ObjectMapper mapper = new ObjectMapper();
	private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
	private final MonthlyReportPayloadCodec codec = new MonthlyReportPayloadCodec(mapper, validation.getValidator());
	private AnnotationConfigApplicationContext context;
	private EntityManagerFactory emf;
	private JdbcTemplate jdbc;
	private JdbcTemplate otherSession;
	private JobOperator jobOperator;
	private Job prepareJob;
	private UUID runId;

	@BeforeAll
	void setup() throws Exception {
		DriverManagerDataSource source = new DriverManagerDataSource(System.getenv("MONTHLY_REPORT_TEST_JDBC_URL"),
			System.getenv("MONTHLY_REPORT_TEST_DB_USER"), System.getenv("MONTHLY_REPORT_TEST_DB_PASSWORD"));
		jdbc = new JdbcTemplate(source);
		jdbc.execute("CREATE SCHEMA " + schema);
		source.setSchema(schema);
		DriverManagerDataSource other = new DriverManagerDataSource(System.getenv("MONTHLY_REPORT_TEST_JDBC_URL"),
			System.getenv("MONTHLY_REPORT_TEST_DB_USER"), System.getenv("MONTHLY_REPORT_TEST_DB_PASSWORD"));
		other.setSchema(schema);
		otherSession = new JdbcTemplate(other);
		jdbc.execute("CREATE TABLE member (id bigint PRIMARY KEY)");
		jdbc.execute("CREATE TABLE notification (id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY)");
		jdbc.execute("CREATE TABLE notification_delivery (notification_id bigint, member_id bigint, "
			+ "channel varchar(20), status varchar(20), fail_reason varchar(200), sent_at timestamp, "
			+ "UNIQUE(notification_id, member_id, channel))");
		jdbc.execute(
			"CREATE TABLE notification_recipient (notification_id bigint, member_id bigint, read_at timestamp)");
		jdbc.execute("CREATE TABLE request_log (member_id bigint, http_method varchar(10), endpoint varchar(500), "
			+ "response_status integer, created_at timestamp)");
		// 감사 컬럼 마이그레이션이 월간 보고서 테이블 전부를 건드리므로 기존 통합 테스트와 같은 순서로 깐다
		new ResourceDatabasePopulator(
			new ClassPathResource("db/migration/V20261005222045__create_monthly_report_member.sql"),
			new ClassPathResource("db/migration/V20261005222046__add_monthly_report_appearance.sql"),
			new ClassPathResource("db/migration/V20261005222052__monthly_report_assets.sql"),
			new ClassPathResource("db/migration/V20261006180000__monthly_report_asset_replacements.sql"),
			new ClassPathResource("db/migration/V20261006160000__allow_monthly_report_face_assets.sql"),
			new ClassPathResource("db/migration/V20261005222053__monthly_report_push.sql"),
			new ClassPathResource("db/migration/V20261005222054__monthly_report_admin.sql"),
			new ClassPathResource("db/migration/V20261005222055__monthly_report_single_member_run.sql"),
			new ClassPathResource("db/migration/V20261005222056__monthly_report_operations.sql"),
			new ClassPathResource("db/migration/V20261006055838__add_monthly_report_push_lease.sql"),
			new ClassPathResource("db/migration/V20261130003531__monthly_report_auto_approval.sql"),
			new ClassPathResource("db/migration/V20261130031243__monthly_report_run_retry_count.sql"),
			new ClassPathResource("db/migration/V20261130030814__create_spring_batch_metadata.sql"))
			.execute(source);
		jdbc.execute(new ClassPathResource("db/migration/V20261006055839__add_monthly_report_admin_audit.sql")
			.getContentAsString(StandardCharsets.UTF_8));

		LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
		factory.setDataSource(source);
		factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
		factory.setManagedTypes(
			PersistenceManagedTypes.of(MonthlyReportRun.class.getName(), MonthlyReportDraft.class.getName()));
		factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate"));
		factory.afterPropertiesSet();
		emf = factory.getObject();
		JpaRepositoryFactory repos = new JpaRepositoryFactory(
			SharedEntityManagerCreator.createSharedEntityManager(emf));

		MonthlyReportBatchProperties properties = new MonthlyReportBatchProperties();
		properties.setPrepareChunkSize(2);
		context = new AnnotationConfigApplicationContext();
		context.registerBean("dataSource", DataSource.class, () -> source);
		context.registerBean("transactionManager", JpaTransactionManager.class, () -> new JpaTransactionManager(emf));
		context.registerBean(MonthlyReportRunRepository.class,
			() -> repos.getRepository(MonthlyReportRunRepository.class));
		context.registerBean(MonthlyReportDraftRepository.class,
			() -> repos.getRepository(MonthlyReportDraftRepository.class));
		context.registerBean(MonthlyReportPreparation.class, () -> preparation);
		context.registerBean(MonthlyReportTargetReader.class, () -> targets);
		context.registerBean(MonthlyReportSourceHistoryRepository.class, () -> history);
		context.registerBean(MonthlyReportIngestRecoveryService.class, () -> recovery);
		context.registerBean(MonthlyReportPayloadCodec.class, () -> codec);
		context.registerBean(MonthlyReportBatchProperties.class, () -> properties);
		context.register(BatchInfra.class, MonthlyReportPrepareJobConfig.class, MonthlyReportPrepareStateService.class);
		context.refresh();
		jobOperator = context.getBean(JobOperator.class);
		prepareJob = context.getBean(MonthlyReportPrepareJobConfig.JOB_NAME, Job.class);
	}

	@BeforeEach
	void fixtures() {
		jdbc.execute("TRUNCATE monthly_report_draft, monthly_report_run, member CASCADE");
		jdbc.execute("INSERT INTO member VALUES (1), (2), (3), (4), (5)");
		reset(preparation, targets, history, recovery);
		runId = UUID.randomUUID();
		jdbc.update("INSERT INTO monthly_report_run (id, year_month, asset_version, state, created_at) "
			+ "VALUES (?, ?, 'v1', 'PREPARING', now())", runId, MONTH);
		when(history.findCoveredFrom()).thenReturn(LocalDateTime.of(2025, 12, 1, 0, 0));
		when(targets.isEligible(anyLong(), eq(MONTH))).thenReturn(true);
		when(targets.nextPage(eq(MONTH), anyLong(), anyInt())).thenAnswer(call -> {
			long after = call.getArgument(1);
			List<Long> rest = List.of(1L, 2L, 3L, 4L, 5L).stream().filter(id -> id > after).toList();
			return new SliceImpl<>(rest, PageRequest.of(0, call.getArgument(2)), false);
		});
		when(preparation.prepare(anyLong(), anyString(), anyString()))
			.thenAnswer(call -> prepared(call.getArgument(0)));
	}

	@AfterAll
	void cleanup() {
		if (context != null) {
			context.close();
		}
		if (emf != null) {
			emf.close();
		}
		if (jdbc != null) {
			jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
		}
		validation.close();
	}

	@Test
	@DisplayName("초안이 jsonb 로 저장되고 작업이 검토 상태가 된다")
	void storesDraftsAndMovesRunToReview() throws Exception {
		JobExecution execution = run();

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count("SELECT count(*) FROM monthly_report_draft WHERE state = 'PREPARED' AND payload IS NOT NULL"))
			.isEqualTo(5);
		assertThat(jdbc.queryForObject("SELECT payload->>'memberId' FROM monthly_report_draft WHERE member_id = 3",
			String.class)).isEqualTo("3");
		assertThat(jdbc.queryForObject("SELECT state || '/' || scan_complete || '/' || after_member_id "
			+ "FROM monthly_report_run WHERE id = ?", String.class, runId)).isEqualTo("REVIEW/true/5");
		assertThat(count("SELECT count(*) FROM BATCH_JOB_EXECUTION WHERE STATUS = 'COMPLETED'")).isPositive();
	}

	@Test
	@DisplayName("묶음 도중 쓰기가 실패하면 그 묶음의 초안과 커서가 함께 되돌려지고, 다시 돌리면 그 묶음부터 이어진다")
	void failedChunkRollsBackDraftsAndCursorTogether() throws Exception {
		// 회원 4를 계산하는 사이 다른 트랜잭션이 작업을 멈춘다 → 묶음 [3,4] 의 커서 전진이 0건이 되어 쓰기가 실패한다
		doAnswer(call -> {
			// 계산은 자기 읽기 전용 트랜잭션 안에서 돈다 — "다른 트랜잭션"은 별도 연결로 흉내 낸다
			otherSession.update(
				"UPDATE monthly_report_run SET state = 'BLOCKED', error_code = 'TEST_STOP' WHERE id = ?",
				runId);
			return prepared(4L);
		}).when(preparation).prepare(eq(4L), anyString(), anyString());

		JobExecution first = run();

		assertThat(first.getStatus()).isEqualTo(BatchStatus.FAILED);
		// [1,2] 는 커밋돼 남았고, [3,4] 는 초안 3까지 저장을 시도했지만 묶음째 되돌려졌다
		assertThat(jdbc.queryForList("SELECT member_id FROM monthly_report_draft ORDER BY member_id", Long.class))
			.containsExactly(1L, 2L);
		assertThat(count("SELECT after_member_id FROM monthly_report_run WHERE id = '" + runId + "'")).isEqualTo(2);

		// 멈춘 원인이 풀리면(작업이 다시 생성 중) 같은 실행을 이어서 돌린다
		jdbc.update("UPDATE monthly_report_run SET state = 'PREPARING', error_code = NULL WHERE id = ?", runId);
		doAnswer(call -> prepared(4L)).when(preparation).prepare(eq(4L), anyString(), anyString());
		JobExecution second = run();

		assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(second.getJobInstanceId()).isEqualTo(first.getJobInstanceId());
		assertThat(jdbc.queryForList("SELECT member_id FROM monthly_report_draft WHERE state = 'PREPARED' "
			+ "ORDER BY member_id", Long.class)).containsExactly(1L, 2L, 3L, 4L, 5L);
		assertThat(jdbc.queryForObject("SELECT state FROM monthly_report_run WHERE id = ?", String.class, runId))
			.isEqualTo("REVIEW");
		verify(preparation, times(1)).prepare(1L, MONTH, "v1");
		verify(preparation, times(2)).prepare(3L, MONTH, "v1");
	}

	private JobExecution run() throws Exception {
		return jobOperator.start(prepareJob, new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, 0L)
			.toJobParameters());
	}

	private long count(String sql) {
		Long value = jdbc.queryForObject(sql, Long.class);
		return value == null ? 0 : value;
	}

	private Prepared prepared(Long memberId) throws Exception {
		ObjectNode payload = (ObjectNode)mapper.readTree(PAYLOAD);
		payload.put("memberId", memberId);
		payload.put("coverImageKey", "monthly-reports/assets/v1/covers/cat/12.png");
		return new Prepared(codec.read(payload.toString(), memberId, MONTH),
			mapper.createObjectNode().put("fixed", true), Instant.now().minusSeconds(60));
	}

	/** 앱에서는 Boot 가 자동으로 깔아 주는 것을 이 테스트만 손으로 깐다 — 실행은 호출한 스레드에서 끝까지 돈다. */
	@Configuration
	@EnableTransactionManagement
	@EnableBatchProcessing
	@EnableJdbcJobRepository(dataSourceRef = "dataSource", transactionManagerRef = "transactionManager")
	static class BatchInfra {
		// 배치 기반(JobRepository · JobOperator · step 범위)만 등록한다.
	}
}
