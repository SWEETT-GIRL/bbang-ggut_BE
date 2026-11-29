package sweetgirl.imageworker.kafka;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository.Dispatch;
import sweetgirl.croissant.imagesync.service.ImageSyncWorker;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@ConditionalOnProperty(name = "dataops.image-sync.worker.enabled", havingValue = "true")
@ConditionalOnProperty(name = "dataops.image-sync.transport", havingValue = "kafka")
public class ImageKafkaDispatch {
	private static final int HEARTBEAT_INTERVAL_MILLIS = 3000;
	private final ImageSyncRepository requests;
	private final ImageSyncWorker worker;
	private final ObjectMapper mapper;
	private final String bootstrap;
	private final String topic;
	private final String group;
	private final int sessionTimeoutMillis;
	private final long pollMillis;
	private volatile boolean running;
	private final ExecutorService executor = Executors.newFixedThreadPool(2, task -> {
		Thread thread = new Thread(task, "image-kafka-dispatch");
		thread.setDaemon(true);
		return thread;
	});

	public ImageKafkaDispatch(ImageSyncRepository requests, ImageSyncWorker worker, ObjectMapper mapper,
			@Value("${dataops.image-sync.kafka.bootstrap-servers}") String bootstrap,
			@Value("${dataops.image-sync.kafka.topic}") String topic,
			@Value("${dataops.image-sync.kafka.group-id}") String group,
			@Value("${dataops.image-sync.kafka.session-timeout-ms:45000}") int sessionTimeoutMillis,
			@Value("${dataops.image-sync.poll-ms:5000}") long pollMillis) {
		if (bootstrap.isBlank() || group.isBlank() || !topic.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,248}")) {
			throw new IllegalArgumentException("이미지 Kafka 접속 주소, 토픽 및 그룹을 지정해야 합니다");
		}
		if (pollMillis <= 0) {
			throw new IllegalArgumentException("이미지 처리 조회 간격은 양수여야 합니다");
		}
		if (sessionTimeoutMillis <= HEARTBEAT_INTERVAL_MILLIS) {
			throw new IllegalArgumentException("Kafka 세션 제한 시간은 하트비트 간격보다 길어야 합니다");
		}
		this.requests = requests;
		this.worker = worker;
		this.mapper = mapper;
		this.bootstrap = bootstrap;
		this.topic = topic;
		this.group = group;
		this.sessionTimeoutMillis = sessionTimeoutMillis;
		this.pollMillis = pollMillis;
	}

	@PostConstruct
	void start() {
		running = true;
		executor.submit(() -> supervise("발행", this::publish));
		executor.submit(() -> supervise("소비", this::consume));
	}

	private void supervise(String operation, Runnable task) {
		while (running && !Thread.currentThread().isInterrupted()) {
			try {
				task.run();
			} catch (RuntimeException failure) {
				if (running) {
					log.warn("이미지 Kafka {} 실패. 재시도합니다", operation, failure);
					pause(500);
				}
			}
		}
	}

	private void publish() {
		Map<String, Object> config = Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
			ProducerConfig.ACKS_CONFIG, "all", ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
			ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000, ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10000,
			ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
		KafkaProducer<String, String> producer = new KafkaProducer<>(config, new StringSerializer(),
			new StringSerializer());
		try {
			while (running && !Thread.currentThread().isInterrupted()) {
				List<Dispatch> items = requests.dispatchable();
				if (items.isEmpty()) {
					pause(pollMillis);
				}
				for (Dispatch item : items) {
					if (!running) {
						return;
					}
					producer.send(new ProducerRecord<>(topic, Long.toString(item.storeId()),
						mapper.writeValueAsString(item))).get();
					requests.markDispatched(item);
				}
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		} catch (ExecutionException failure) {
			throw new IllegalStateException("이미지 Kafka 발행 ACK 실패", failure.getCause());
		} finally {
			producer.close(Duration.ofSeconds(2));
		}
	}

	private void consume() {
		Map<String, Object> config = Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
			ConsumerConfig.GROUP_ID_CONFIG, group, ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
			ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false, ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false,
			ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1, ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 900000,
			ConsumerConfig.GROUP_PROTOCOL_CONFIG, "classic", ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG,
			HEARTBEAT_INTERVAL_MILLIS, ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, sessionTimeoutMillis);
		KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config,
			new StringDeserializer(), new StringDeserializer());
		try {
			consumer.subscribe(List.of(topic));
			while (running && !Thread.currentThread().isInterrupted()) {
				for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
					if (!running) {
						return;
					}
					TopicPartition partition = new TopicPartition(record.topic(), record.partition());
					if (handle(record)) {
						consumer.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)),
							Duration.ofSeconds(5));
					} else {
						consumer.seek(partition, record.offset());
						pause(100);
					}
				}
			}
		} finally {
			consumer.close(Duration.ofSeconds(2));
		}
	}

	private boolean handle(ConsumerRecord<String, String> record) {
		Dispatch item = decode(record);
		return item == null || worker.runDispatched(item);
	}

	private Dispatch decode(ConsumerRecord<String, String> record) {
		try {
			Dispatch item = record.value() == null ? null : mapper.readValue(record.value(), Dispatch.class);
			if (item != null && item.requestId() != null && item.storeId() > 0 && item.generation() >= 0
				&& Long.toString(item.storeId()).equals(record.key())) {
				return item;
			}
		} catch (JacksonException invalid) {
			log.debug("이미지 Kafka 메시지 형식 오류", invalid);
		}
		log.warn("잘못된 이미지 Kafka 메시지 partition={} offset={}", record.partition(), record.offset());
		return null;
	}

	@PreDestroy
	void close() {
		running = false;
		executor.shutdown();
		try {
			if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
				executor.shutdownNow();
			}
		} catch (InterruptedException interrupted) {
			executor.shutdownNow();
			Thread.currentThread().interrupt();
		}
	}

	private static void pause(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
