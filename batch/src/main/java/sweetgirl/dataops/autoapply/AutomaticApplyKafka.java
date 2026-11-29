package sweetgirl.dataops.autoapply;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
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
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Slf4j
@Component
@ConditionalOnProperty(name = "dataops.kafka.enabled", havingValue = "true")
class AutomaticApplyKafka implements SmartLifecycle {
    private static final int SHUTDOWN_WAIT_SECONDS = 30;
    private static final int INTERRUPTED_WAIT_SECONDS = 2;
    private final AutomaticApplyOutbox outbox;
    private final AutomaticApplyCommandService service;
    private final ObjectMapper mapper;
    private final String bootstrap;
    private final String topic;
    private final String group;
    private final AtomicBoolean running = new AtomicBoolean();
    private ExecutorService workers;

    AutomaticApplyKafka(AutomaticApplyOutbox outbox, AutomaticApplyCommandService service, ObjectMapper mapper,
            @Value("${DATAOPS_KAFKA_BOOTSTRAP_SERVERS:}") String bootstrap,
            @Value("${DATAOPS_KAFKA_TOPIC:}") String topic, @Value("${DATAOPS_KAFKA_GROUP_ID:}") String group) {
        if (bootstrap.isBlank() || !topic.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,248}") || group.isBlank())
            throw new IllegalArgumentException("Kafka bootstrap servers, topic and group are required");
        this.outbox = outbox;
        this.service = service;
        this.mapper = mapper;
        this.bootstrap = bootstrap;
        this.topic = topic;
        this.group = group;
    }

    @Override
    public synchronized void start() {
        if (running.get()) return;
        if (workers != null && !workers.isTerminated()) throw new IllegalStateException("Previous Kafka workers are still running");
        workers = Executors.newFixedThreadPool(2, task -> {
            Thread worker = new Thread(task, "dataops-kafka-apply");
            worker.setDaemon(true);
            return worker;
        });
        running.set(true);
        workers.submit(() -> retry("outbox 발행", this::publish));
        workers.submit(() -> retry("이벤트 소비", this::consume));
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public int getPhase() {
        // HTTP 서버가 요청을 닫은 뒤, DB 빈이 파괴되기 전에 이미 시작한 반영을 끝낸다.
        return 0;
    }

    @Override
    @PreDestroy
    public synchronized void stop() {
        if (!running.getAndSet(false)) return;
        workers.shutdown();
        log.info("Kafka 작업 종료 대기 최대 {}초", SHUTDOWN_WAIT_SECONDS);
        try {
            if (workers.awaitTermination(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.info("Kafka 작업 종료 완료");
                return;
            }
            log.warn("Kafka 작업 종료 제한 시간 초과. 남은 작업에 인터럽트를 보냅니다.");
            workers.shutdownNow();
            if (!workers.awaitTermination(INTERRUPTED_WAIT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("Kafka 작업이 인터럽트 이후에도 실행 중입니다.");
            }
        } catch (InterruptedException interrupted) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void retry(String operation, Runnable work) {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                work.run();
            } catch (RuntimeException failure) {
                if (running.get()) log.warn("Kafka {} 실패. 원장을 유지하고 재시도합니다.", operation, failure);
                pause(2000);
            }
        }
    }

    private void publish() {
        Map<String, Object> settings = new HashMap<>();
        settings.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        settings.put(ProducerConfig.ACKS_CONFIG, "all");
        settings.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        settings.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3000);
        settings.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 10000);
        settings.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5000);
        KafkaProducer<String, String> producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer());
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                if (!outbox.publishNext(event -> send(producer, event))) pause(500);
            }
        } finally {
            producer.close(Duration.ofSeconds(2));
        }
    }

    private void send(KafkaProducer<String, String> producer, AutomaticApplyOutbox.Event event) {
        try {
            producer.send(new ProducerRecord<>(topic, Long.toString(event.storeId()), mapper.writeValueAsString(event))).get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kafka 발행 중단", interrupted);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("Kafka 발행 ACK 실패", failure.getCause());
        }
    }

    private void consume() {
        Map<String, Object> settings = new HashMap<>();
        settings.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        settings.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        settings.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        settings.put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        settings.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        settings.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 1);
        KafkaConsumer<String, String> consumer = new KafkaConsumer<>(settings, new StringDeserializer(), new StringDeserializer());
        try {
            consumer.subscribe(List.of(topic));
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (!running.get()) return;
                    AutomaticApplyOutbox.Event event = mapper.readValue(record.value(), AutomaticApplyOutbox.Event.class);
                    if (!Long.toString(event.storeId()).equals(record.key())) throw new IllegalArgumentException("Kafka store key mismatch");
                    boolean applied = service.consume(event, outbox);
                    consumer.commitSync(Map.of(new TopicPartition(record.topic(), record.partition()),
                        new OffsetAndMetadata(record.offset() + 1)), Duration.ofSeconds(5));
                    if (!applied) log.info("Kafka 반영 결과 재사용 eventId={} offset={}", event.eventId(), record.offset());
                }
            }
        } finally {
            consumer.close(Duration.ofSeconds(2));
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
