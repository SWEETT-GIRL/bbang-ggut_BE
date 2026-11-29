package sweetgirl.imageworker;

import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.external.aws.config.AwsProperties;
import sweetgirl.croissant.external.aws.config.S3Config;
import sweetgirl.croissant.external.aws.repository.S3KeyReferenceJdbcRepository;
import sweetgirl.croissant.external.aws.util.ImageDownloader;
import sweetgirl.croissant.imagesync.MenuImageSyncScheduler;
import sweetgirl.croissant.imagesync.repository.ImageAssetRepository;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.service.ImageSyncWorker;
import sweetgirl.imageworker.kafka.ImageKafkaDispatch;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration(exclude = {HibernateJpaAutoConfiguration.class, DataJpaRepositoriesAutoConfiguration.class,
	FlywayAutoConfiguration.class})
@EnableConfigurationProperties(AwsProperties.class)
@Import({MenuImageSyncScheduler.class, ImageSyncWorker.class, ImageSyncRepository.class, ImageAssetRepository.class,
	ImageDownloader.class, S3KeyReferenceJdbcRepository.class, S3Config.class, S3Service.class,
	ImageKafkaDispatch.class})
public class ImageWorkerApplication {
	public ImageWorkerApplication(@Value("${dataops.image-sync.transport:db}") String transport) {
		if (!"db".equalsIgnoreCase(transport) && !"kafka".equalsIgnoreCase(transport)) {
			throw new IllegalArgumentException("이미지 워커 전달 방식은 db 또는 kafka여야 합니다");
		}
	}

	public static void run(String[] args) {
		SpringApplication app = new SpringApplication(ImageWorkerApplication.class);
		app.setWebApplicationType(WebApplicationType.NONE);
		app.setDefaultProperties(Map.of("spring.config.name", "image-worker"));
		app.run(args);
	}
}
