package sweetgirl.dataops.sync.repository;

import static org.assertj.core.api.Assertions.*;
import java.util.UUID;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.transaction.TestTransaction;
import sweetgirl.dataops.DataopsApplication;
import sweetgirl.dataops.config.persistence.JpaConfig;
import sweetgirl.dataops.sync.entity.StoreSyncState;
import sweetgirl.dataops.sync.enums.SyncSource;
import sweetgirl.dataops.sync.enums.SyncTier;

@DataJpaTest(properties="spring.config.name="+DataopsApplication.CONFIG_NAME)
@Import(JpaConfig.class)
class SyncReservationMappingTest {
    @Autowired private EntityManagerFactory factory;
    @Autowired private EntityManager entityManager;
    @Autowired private StoreSyncStateRepository repository;

    @Test void stale_entity_updates_cannot_clear_a_jdbc_owned_reservation() {
        EntityManager competing=factory.createEntityManager();Long id=null;
        try {
            competing.getTransaction().begin();
            var state=StoreSyncState.builder().storeId(999001L).source(SyncSource.NAVER).externalId("local").tier(SyncTier.T1).build();
            competing.persist(state);competing.getTransaction().commit();id=state.getId();
            var stale=repository.findById(id).orElseThrow();assertThat(stale.getRefreshRunId()).isNull();
            UUID reservation=UUID.randomUUID();
            competing.getTransaction().begin();
            competing.createNativeQuery("UPDATE store_sync_state SET refresh_run_id=? WHERE id=?")
                .setParameter(1,reservation).setParameter(2,id).executeUpdate();
            competing.getTransaction().commit();
            stale.changeTier(SyncTier.T0);entityManager.flush();entityManager.refresh(stale);
            assertThat(stale.getRefreshRunId()).isEqualTo(reservation);
            assertThat(stale.getTier()).isEqualTo(SyncTier.T0);
        } finally {
            TestTransaction.flagForRollback();TestTransaction.end();
            if(competing.getTransaction().isActive())competing.getTransaction().rollback();
            if(id!=null) { competing.getTransaction().begin();competing.remove(competing.find(StoreSyncState.class,id));competing.getTransaction().commit(); }
            competing.close();
        }
    }
}
