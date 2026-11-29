import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;

class KafkaFixture {
    public static void main(String[] args) throws Exception {
        Map<String, Object> settings = Map.of("bootstrap.servers", "127.0.0.1:29087");
        String topic = args[1];
        if (!topic.startsWith("dataops-apply-local-")) throw new IllegalArgumentException("Unexpected fixture topic");
        switch (args[0]) {
            case "create" -> {
                try (Admin admin = Admin.create(settings)) {
                    admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(15, TimeUnit.SECONDS);
                }
            }
            case "replay" -> {
                KafkaProducer<String, String> producer = new KafkaProducer<>(settings, new StringSerializer(), new StringSerializer());
                try {
                    System.out.println(producer.send(new ProducerRecord<>(topic, args[2], args[3]))
                        .get(15, TimeUnit.SECONDS).offset());
                } finally {
                    producer.close(Duration.ofSeconds(3));
                }
            }
            case "offset" -> {
                try (Admin admin = Admin.create(settings)) {
                    Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(topic + "-consumer")
                        .partitionsToOffsetAndMetadata().get(15, TimeUnit.SECONDS);
                    System.out.println(offsets.getOrDefault(new TopicPartition(topic, 0), new OffsetAndMetadata(0)).offset());
                }
            }
            default -> throw new IllegalArgumentException("Unknown fixture action");
        }
    }
}
