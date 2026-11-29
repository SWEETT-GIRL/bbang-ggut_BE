package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

class RefreshBatchConfigurationTest {
    @Test
    void coordinator_configuration_does_not_register_batch_infrastructure_in_server_profiles() {
        for (String profile : List.of("", "prod")) {
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                if (!profile.isEmpty()) context.getEnvironment().setActiveProfiles(profile);
                context.register(RefreshBatchConfiguration.class);
                context.refresh();

                assertThat(context.getBeansOfType(RefreshBatchConfiguration.class)).isEmpty();
                assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
                assertThat(context.getBeansOfType(PlatformTransactionManager.class)).isEmpty();
                assertThat(context.getBeansOfType(JobRepository.class)).isEmpty();
                assertThat(context.getBeansOfType(Job.class)).isEmpty();
            }
        }
    }
}
