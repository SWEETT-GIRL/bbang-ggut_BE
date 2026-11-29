package sweetgirl.dataops.autoapply;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "dataops.kafka.enabled", havingValue = "true")
class AutomaticApplyOutbox {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;

    AutomaticApplyOutbox(DataSource source, PlatformTransactionManager manager, ObjectMapper mapper) {
        this.jdbc = new JdbcTemplate(source);
        this.transaction = new TransactionTemplate(manager);
        this.mapper = mapper;
    }

    record Event(int version, UUID eventId, String captureId, long storeId) {}
    record Entry(Event event, Set<Long> approved, AutomaticApplyResponseDto result) {}

    Optional<Entry> find(String captureId) {
        return jdbc.query("""
            SELECT event_id,store_id,approved_proposals::text,result::text
            FROM response_auto_apply_outbox WHERE capture_id=?
            """, (row, index) -> {
                String result = row.getString(4);
                return new Entry(new Event(1, row.getObject(1, UUID.class), captureId, row.getLong(2)),
                    Set.of(mapper.readValue(row.getString(3), Long[].class)),
                    result == null ? null : mapper.readValue(result, AutomaticApplyResponseDto.class));
            }, captureId).stream().findFirst();
    }

    void save(String captureId, long storeId, List<Long> approved, AutomaticApplyResponseDto result) {
        jdbc.update("""
            INSERT INTO response_auto_apply_outbox(capture_id,event_id,store_id,approved_proposals,result,completed_at)
            VALUES (?,?,?,CAST(? AS jsonb),CAST(? AS jsonb),CASE WHEN ? THEN now() ELSE NULL END)
            """, captureId, UUID.randomUUID(), storeId,
            mapper.writeValueAsString(approved), result == null ? null : mapper.writeValueAsString(result), result != null);
    }

    boolean publishNext(Consumer<Event> send) {
        return Boolean.TRUE.equals(transaction.execute(status -> {
            List<Event> events = jdbc.query("""
                SELECT event_id,capture_id,store_id FROM response_auto_apply_outbox
                WHERE published_at IS NULL AND result IS NULL
                ORDER BY created_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (row, index) -> new Event(1, row.getObject(1, UUID.class), row.getString(2), row.getLong(3)));
            if (events.isEmpty()) return false;
            Event event = events.get(0);
            send.accept(event);
            jdbc.update("UPDATE response_auto_apply_outbox SET published_at=now() WHERE event_id=?", event.eventId());
            return true;
        }));
    }

    void complete(Event event, AutomaticApplyResponseDto result) {
        int updated = jdbc.update("""
            UPDATE response_auto_apply_outbox SET result=CAST(? AS jsonb),completed_at=now()
            WHERE event_id=? AND result IS NULL
            """, mapper.writeValueAsString(result), event.eventId());
        if (updated != 1) throw new IllegalStateException("Outbox result was not recorded: " + event.eventId());
    }
}
