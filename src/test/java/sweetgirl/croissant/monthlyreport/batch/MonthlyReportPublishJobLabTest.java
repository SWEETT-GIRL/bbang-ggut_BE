package sweetgirl.croissant.monthlyreport.batch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.MONTH;
import static sweetgirl.croissant.monthlyreport.MonthlyReportFixtures.PAYLOAD;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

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
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.persistence.EntityManagerFactory;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import sweetgirl.croissant.alarm.entity.Notification;
import sweetgirl.croissant.alarm.service.NotificationRecorder;
import sweetgirl.croissant.member.entity.Member;
import sweetgirl.croissant.member.service.MemberReader;
import sweetgirl.croissant.monthlyreport.MonthlyReportFixtures;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportDraft;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportPush;
import sweetgirl.croissant.monthlyreport.admin.entity.MonthlyReportRun;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportDraftRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportPushRepository;
import sweetgirl.croissant.monthlyreport.admin.repository.MonthlyReportRunRepository;
import sweetgirl.croissant.monthlyreport.admin.service.MonthlyReportAdminPublisher;
import sweetgirl.croissant.monthlyreport.batch.prepare.MonthlyReportPrepareJobConfig;
import sweetgirl.croissant.monthlyreport.batch.publish.MonthlyReportPublishJobConfig;
import sweetgirl.croissant.monthlyreport.batch.publish.MonthlyReportPublishStateService;
import sweetgirl.croissant.monthlyreport.config.MonthlyReportBatchProperties;
import sweetgirl.croissant.monthlyreport.entity.MonthlyReportMember;
import sweetgirl.croissant.monthlyreport.entity.MonthlyReportNotification;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportNotificationRepository;
import sweetgirl.croissant.monthlyreport.repository.MonthlyReportRepository;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportNotificationService;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPayloadCodec;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportPublicationService;
import sweetgirl.croissant.monthlyreport.service.MonthlyReportTargetReader;

/**
 * 발행 Job 을 실제 PostgreSQL · 실제 발행기로 돌린다. 메모리 대역으로는 볼 수 없는 것을 본다 —
 * 회원마다 보고서 · 알림 · 푸시 예약이 함께 남는가, 묶음이 되돌려진 뒤 다시 돌아도 그것들이 두 번 만들어지지 않는가.
 *
 * <p>전용 PostgreSQL 의 임의 이름 스키마에서만 돈다. 운영 · 개발 스키마는 건드리지 않는다.
 */
@Tag("lab")
@EnabledIfEnvironmentVariable(named = "MONTHLY_REPORT_TEST_JDBC_URL", matches = ".+")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MonthlyReportPublishJobLabTest {
	private final String schema = "monthly_publish_" + UUID.randomUUID().toString().replace("-", "");
	private final MonthlyReportTargetReader targets = mock(MonthlyReportTargetReader.class);
	private final MemberReader members = mock(MemberReader.class);
	private final NotificationRecorder recorder = mock(NotificationRecorder.class);
	private final MonthlyReportNotificationService legacyNotifications = mock(MonthlyReportNotificationService.class);
	private final ObjectMapper mapper = new ObjectMapper();
	private final ValidatorFactory validation = Validation.buildDefaultValidatorFactory();
	private final MonthlyReportPayloadCodec codec = new MonthlyReportPayloadCodec(mapper, validation.getValidator());
	private final AtomicBoolean draftSaveBroken = new AtomicBoolean(false);
	private AnnotationConfigApplicationContext context;
	private EntityManagerFactory emf;
	private JdbcTemplate jdbc;
	private JobOperator jobOperator;
	private Job publishJob;
	private MonthlyReportDraftRepository realDrafts;
	private TransactionTemplate tx;
	private UUID runId;
	private Instant pushAt;

	@BeforeAll
	void setup() throws Exception {
		DriverManagerDataSource source = new DriverManagerDataSource(System.getenv("MONTHLY_REPORT_TEST_JDBC_URL"),
			System.getenv("MONTHLY_REPORT_TEST_DB_USER"), System.getenv("MONTHLY_REPORT_TEST_DB_PASSWORD"));
		jdbc = new JdbcTemplate(source);
		jdbc.execute("CREATE SCHEMA " + schema);
		source.setSchema(schema);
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
		factory.setManagedTypes(PersistenceManagedTypes.of(MonthlyReportRun.class.getName(),
			MonthlyReportDraft.class.getName(), MonthlyReportPush.class.getName(), MonthlyReportMember.class.getName(),
			MonthlyReportNotification.class.getName()));
		factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate"));
		factory.afterPropertiesSet();
		emf = factory.getObject();
		JpaRepositoryFactory repos = new JpaRepositoryFactory(
			SharedEntityManagerCreator.createSharedEntityManager(emf));
		realDrafts = repos.getRepository(MonthlyReportDraftRepository.class);
		// 실제 저장소에 그대로 넘기되, 테스트가 원할 때 한 회원의 초안 저장만 실패시킬 수 있게 감싼다
		MonthlyReportDraftRepository drafts = mock(MonthlyReportDraftRepository.class, delegatesTo(realDrafts));
		doAnswer(call -> {
			MonthlyReportDraft draft = call.getArgument(0);
			if (draftSaveBroken.get() && draft.getId().getMemberId() == 4L) {
				throw new IllegalStateException("DB 연결이 끊겼다");
			}
			return realDrafts.save(draft);
		}).when(drafts).save(any(MonthlyReportDraft.class));

		MonthlyReportBatchProperties properties = new MonthlyReportBatchProperties();
		properties.setPublishChunkSize(2);
		context = new AnnotationConfigApplicationContext();
		context.registerBean("dataSource", DataSource.class, () -> source);
		context.registerBean("transactionManager", JpaTransactionManager.class, () -> new JpaTransactionManager(emf));
		context.registerBean(MonthlyReportRunRepository.class,
			() -> repos.getRepository(MonthlyReportRunRepository.class));
		context.registerBean(MonthlyReportDraftRepository.class, () -> drafts);
		context.registerBean(MonthlyReportRepository.class, () -> repos.getRepository(MonthlyReportRepository.class));
		context.registerBean(MonthlyReportNotificationRepository.class,
			() -> repos.getRepository(MonthlyReportNotificationRepository.class));
		context.registerBean(MonthlyReportPushRepository.class,
			() -> repos.getRepository(MonthlyReportPushRepository.class));
		context.registerBean(MonthlyReportTargetReader.class, () -> targets);
		context.registerBean(MemberReader.class, () -> members);
		context.registerBean(NotificationRecorder.class, () -> recorder);
		context.registerBean(MonthlyReportNotificationService.class, () -> legacyNotifications);
		context.registerBean(ObjectMapper.class, () -> mapper);
		context.registerBean(MonthlyReportPayloadCodec.class, () -> codec);
		context.registerBean(MonthlyReportBatchProperties.class, () -> properties);
		context.register(BatchInfra.class, MonthlyReportPublicationService.class, MonthlyReportAdminPublisher.class,
			MonthlyReportPublishJobConfig.class, MonthlyReportPublishStateService.class);
		context.refresh();
		jobOperator = context.getBean(JobOperator.class);
		publishJob = context.getBean(MonthlyReportPublishJobConfig.JOB_NAME, Job.class);
		tx = new TransactionTemplate(context.getBean(JpaTransactionManager.class));
	}

	@BeforeEach
	void fixtures() {
		jdbc.execute("TRUNCATE monthly_report_push, monthly_report_draft, monthly_report_run, monthly_report_member, "
			+ "notification, notification_recipient, member CASCADE");
		jdbc.execute("INSERT INTO member VALUES (1), (2), (3), (4), (5)");
		reset(targets, members, recorder, legacyNotifications);
		draftSaveBroken.set(false);
		runId = UUID.randomUUID();
		pushAt = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
		jdbc.update("INSERT INTO monthly_report_run (id, year_month, asset_version, state, scan_complete, push_at, "
			+ "created_at) VALUES (?, ?, 'v1', 'PUBLISHING', true, ?, now())", runId, MONTH,
			java.sql.Timestamp.from(pushAt));
		tx.executeWithoutResult(status -> {
			for (long memberId = 1; memberId <= 5; memberId++) {
				MonthlyReportDraft draft = MonthlyReportDraft.create(runId, memberId, MONTH);
				draft.prepare(payloadOf(memberId), "{\"fixed\":true}", Instant.now().minusSeconds(60));
				realDrafts.save(draft);
			}
		});
		when(targets.isEligible(anyLong(), eq(MONTH))).thenReturn(true);
		when(members.getMember(anyLong())).thenAnswer(call -> {
			Member member = MonthlyReportFixtures.eligibleMember("부하회원");
			ReflectionTestUtils.setField(member, "id", call.getArgument(0));
			return member;
		});
		when(recorder.recordFor(any(), any(), any())).thenAnswer(call -> {
			Notification notification = call.getArgument(0);
			Long id = jdbc.queryForObject("INSERT INTO notification DEFAULT VALUES RETURNING id", Long.class);
			ReflectionTestUtils.setField(notification, "id", id);
			return notification;
		});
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
	@DisplayName("회원마다 보고서 · 알림 · 푸시 예약이 함께 남고 작업이 완료된다")
	void publishesReportNotificationAndPushReservationForEveryMember() throws Exception {
		JobExecution execution = run();

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count("SELECT count(*) FROM monthly_report_member WHERE status = 'PUBLISHED'")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM notification")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM monthly_report_push WHERE send_at = '" + java.sql.Timestamp.from(pushAt)
			+ "'")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM monthly_report_draft WHERE state = 'PUBLISHED'")).isEqualTo(5);
		assertThat(jdbc.queryForObject("SELECT state FROM monthly_report_run WHERE id = ?", String.class, runId))
			.isEqualTo("COMPLETE");
	}

	@Test
	@DisplayName("묶음이 되돌려져도 이미 발행된 회원은 다시 만들지 않는다 — 알림 · 푸시 예약이 두 번 생기지 않는다")
	void rerunAfterChunkRollbackDoesNotDuplicateNotificationsOrPushes() throws Exception {
		// 묶음 [3,4]: 두 회원 모두 발행(각자 커밋)된 뒤 4번의 초안 상태 저장이 실패한다 → 묶음의 초안 상태만 되돌려진다
		draftSaveBroken.set(true);

		JobExecution first = run();

		assertThat(first.getStatus()).isEqualTo(BatchStatus.FAILED);
		// 발행 자체는 회원별로 이미 커밋돼 남아 있고, 초안은 여전히 "준비됨"이다 — 둘이 어긋난 상태
		assertThat(count("SELECT count(*) FROM monthly_report_member WHERE status = 'PUBLISHED'")).isEqualTo(4);
		assertThat(jdbc.queryForList("SELECT member_id FROM monthly_report_draft WHERE state = 'PREPARED' "
			+ "ORDER BY member_id", Long.class)).containsExactly(3L, 4L, 5L);
		assertThat(jdbc.queryForObject("SELECT state FROM monthly_report_run WHERE id = ?", String.class, runId))
			.isEqualTo("PUBLISHING");

		draftSaveBroken.set(false);
		JobExecution second = run();

		assertThat(second.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(second.getJobInstanceId()).isEqualTo(first.getJobInstanceId());
		assertThat(count("SELECT count(*) FROM monthly_report_member WHERE status = 'PUBLISHED'")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM notification")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM monthly_report_push")).isEqualTo(5);
		assertThat(count("SELECT count(*) FROM (SELECT member_id FROM monthly_report_push GROUP BY member_id "
			+ "HAVING count(*) > 1) duplicated")).isZero();
		assertThat(count("SELECT count(*) FROM monthly_report_draft WHERE state = 'PUBLISHED'")).isEqualTo(5);
		assertThat(jdbc.queryForObject("SELECT state FROM monthly_report_run WHERE id = ?", String.class, runId))
			.isEqualTo("COMPLETE");
	}

	@Test
	@DisplayName("한 회원의 발행 실패는 그 회원의 보고서 · 알림 · 푸시 예약만 되돌리고, 작업은 멈춤으로 남는다")
	void memberPublicationFailureRollsBackOnlyThatMember() throws Exception {
		// 3번 회원의 알림 기록이 실패한다 → 그 회원의 발행 트랜잭션(보고서 포함)이 통째로 되돌려져야 한다
		doThrow(new IllegalStateException("알림 저장 실패")).when(recorder)
			.recordFor(any(), argThat(member -> member != null && Long.valueOf(3L).equals(member.getId())), any());

		JobExecution execution = run();

		assertThat(execution.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(count("SELECT count(*) FROM monthly_report_member WHERE member_id = 3")).isZero();
		assertThat(count("SELECT count(*) FROM monthly_report_push WHERE member_id = 3")).isZero();
		assertThat(count("SELECT count(*) FROM monthly_report_member WHERE status = 'PUBLISHED'")).isEqualTo(4);
		assertThat(jdbc.queryForObject("SELECT state FROM monthly_report_draft WHERE member_id = 3", String.class))
			.isEqualTo("PUBLISH_FAILED");
		assertThat(jdbc.queryForObject("SELECT state || '/' || error_code FROM monthly_report_run WHERE id = ?",
			String.class, runId)).isEqualTo("BLOCKED/PUBLICATION_FAILED");
	}

	private JobExecution run() throws Exception {
		return jobOperator.start(publishJob, new JobParametersBuilder()
			.addString(MonthlyReportPrepareJobConfig.RUN_ID, runId.toString())
			.addLong(MonthlyReportPrepareJobConfig.ROUND, 0L)
			.toJobParameters());
	}

	private long count(String sql) {
		Long value = jdbc.queryForObject(sql, Long.class);
		return value == null ? 0 : value;
	}

	private String payloadOf(long memberId) {
		try {
			ObjectNode payload = (ObjectNode)mapper.readTree(PAYLOAD);
			payload.put("memberId", memberId);
			payload.put("coverImageKey", "monthly-reports/assets/v1/covers/cat/12.png");
			return codec.write(codec.read(payload.toString(), memberId, MONTH), memberId, MONTH);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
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
