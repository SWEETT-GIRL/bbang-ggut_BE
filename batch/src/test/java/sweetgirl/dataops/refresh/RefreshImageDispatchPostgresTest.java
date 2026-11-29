package sweetgirl.dataops.refresh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import sweetgirl.croissant.common.enums.MimeType;
import sweetgirl.croissant.external.aws.S3Service;
import sweetgirl.croissant.external.aws.repository.S3KeyReferenceJdbcRepository;
import sweetgirl.croissant.external.aws.util.ImageDownloader;
import sweetgirl.croissant.imagesync.dto.ImageSyncRequestDto;
import sweetgirl.croissant.imagesync.dto.ImageSyncResponseDto;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.MenuImageSyncResponse;
import sweetgirl.croissant.imagesync.dto.StoreImageSyncRequest;
import sweetgirl.croissant.imagesync.dto.StoreImageSyncResponse;
import sweetgirl.croissant.imagesync.repository.ImageAssetRepository;
import sweetgirl.croissant.imagesync.repository.ImageSyncRepository;
import sweetgirl.croissant.imagesync.service.ImageSyncWorker;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DATAOPS_IMAGE_DISPATCH_OUTPUT", matches = "/.+")
@Timeout(180)
class RefreshImageDispatchPostgresTest {
    private static final int FAILED_STORE = 9000016;
    private static final int CONTROL_STORE = 9000015;
    private static final String OLD_KEY = "stores/9000016/dataops/fixture-old";
    private static final String ORIGINAL = "https://ldb-phinf.pstatic.net/";
    private static final String KEY = "local-image-dispatch-experiment-only";
    private final JsonMapper mapper = JsonMapper.builder().build();

    @Test
    void one_image_download_failure_does_not_rollback_any_chunk() throws Exception {
        JdbcTemplate serving = localDatabase("soboro");
        JdbcTemplate dataops = localDatabase("dataops");
        DataSourceTransactionManager transaction = new DataSourceTransactionManager(serving.getDataSource());
        ImageSyncRepository requests = new ImageSyncRepository(serving, transaction, mapper);
        ImageAssetRepository assets = new ImageAssetRepository(serving, transaction, requests, mapper);
        ImageDownloader downloader = mock(ImageDownloader.class);
        S3Service storage = mock(S3Service.class);
        S3KeyReferenceJdbcRepository references = mock(S3KeyReferenceJdbcRepository.class);
        when(references.findProtectedKeys()).thenReturn(List.of());
        AtomicBoolean firstDownload = new AtomicBoolean(true);
        when(downloader.download(anyString())).thenAnswer(invocation -> {
            String source = invocation.getArgument(0);
            if (source.endsWith("/fail-once.jpg") && firstDownload.getAndSet(false)) {
                return ImageDownloader.Result.failure("injected temporary origin failure");
            }
            return ImageDownloader.Result.success(new byte[] {1, 2, 3}, MimeType.IMAGE_JPEG);
        });
        ImageSyncWorker worker = new ImageSyncWorker(serving, requests, assets, downloader, storage, references);
        AtomicReference<Exception> probeFailure = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/internal/dataops/", exchange -> serve(exchange, requests, assets, worker, probeFailure));
        Path output = Path.of(System.getenv("DATAOPS_IMAGE_DISPATCH_OUTPUT"));
        http.start();
        try {
            runBatch(output, http.getAddress().getPort());
        } finally {
            http.stop(0);
        }
        assertThat(probeFailure.get()).isNull();
        UUID failedRequest = requestFor(serving, FAILED_STORE);
        UUID controlRequest = requestFor(serving, CONTROL_STORE);
        assertThat(requests.response(failedRequest).status()).isEqualTo("RETRY");
        assertThat(requests.response(controlRequest).status()).isEqualTo("COMPLETED");
        assertThat(imageKey(serving, FAILED_STORE)).isEqualTo(OLD_KEY);
        assertThat(requests.due()).isEmpty();
        assertThat(serving.queryForObject("SELECT attempts FROM menu_image_sync_request WHERE request_id=?",
            Integer.class, failedRequest)).isEqualTo(1);
        long executions = dataops.queryForObject("SELECT count(*) FROM batch_job_execution", Long.class);
        assertThat(executions).isEqualTo(1);
        long metadataEffects = serving.queryForObject("SELECT count(*) FROM experiment_effect", Long.class);
        long accepted = serving.queryForObject("SELECT count(*) FROM menu_image_sync_request", Long.class);
        List<Map<String, Object>> otherRequests = otherRequests(serving, failedRequest);

        // 테스트 DB에서 대기 시간만 당겨 운영 스케줄러와 같은 due 조회로 재시도한다.
        serving.update("UPDATE menu_image_sync_request SET next_attempt_at=now() WHERE request_id=?", failedRequest);
        List<UUID> due = requests.due();
        assertThat(due).containsExactly(failedRequest);
        due.forEach(worker::runOnce);
        assertThat(requests.response(failedRequest).status()).isEqualTo("WAITING");
        assertThat(imageKey(serving, FAILED_STORE)).isEqualTo(OLD_KEY);
        String uploaded = assets.assets(failedRequest).get(0).key();
        assertThat(assets.callback(uploaded, "DONE")).isTrue();
        assertThat(requests.due()).containsExactly(failedRequest);
        requests.due().forEach(worker::runOnce);

        assertThat(requests.response(failedRequest).status()).isEqualTo("COMPLETED");
        assertThat(requests.response(failedRequest).cleanupPending()).isZero();
        assertThat(imageKey(serving, FAILED_STORE)).isEqualTo(uploaded);
        assertThat(requests.due()).isEmpty();
        assertThat(otherRequests(serving, failedRequest)).isEqualTo(otherRequests);
        assertThat(dataops.queryForObject("SELECT count(*) FROM batch_job_execution", Long.class)).isEqualTo(executions);
        assertThat(serving.queryForObject("SELECT count(*) FROM experiment_effect", Long.class)).isEqualTo(metadataEffects);
        assertThat(serving.queryForObject("SELECT count(*) FROM menu_image_sync_request", Long.class)).isEqualTo(accepted);
        verify(downloader, times(2)).download(ORIGINAL + "fail-once.jpg");
        verify(downloader, times(1)).download(ORIGINAL + "control.jpg");
        verify(storage).deleteObject(OLD_KEY);
        Files.writeString(output.resolve("image-worker-result.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of(
            "retryRequestId", failedRequest, "dueRequests", due, "before", "RETRY", "after", "COMPLETED",
            "batchExecutionCount", executions, "imageRequests", accepted, "unchangedOtherRequests", otherRequests.size(),
            "metadataEffects", metadataEffects, "failedImageDownloads", 2, "controlImageDownloads", 1)));
    }

    private JdbcTemplate localDatabase(String database) {
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:postgresql://127.0.0.1:25481/" + database + "?connectTimeout=5", "postgres", "v01-local-only"));
        assertThat(jdbc.queryForObject("SELECT shobj_description(oid,'pg_database') FROM pg_database WHERE datname=current_database()",
            String.class)).isEqualTo("bbang-local-baseline-v01-disposable");
        return jdbc;
    }

    private void serve(HttpExchange exchange, ImageSyncRepository requests, ImageAssetRepository assets,
            ImageSyncWorker worker, AtomicReference<Exception> probeFailure) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod()) || !KEY.equals(exchange.getRequestHeaders().getFirst("X-DataOps-Image-Key"))) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            try {
                byte[] body = exchange.getRequestBody().readAllBytes();
                boolean store = exchange.getRequestURI().getPath().equals("/internal/dataops/store-images");
                ImageSyncRequestDto request = store ? mapper.readValue(body, StoreImageSyncRequest.class).toDto()
                    : mapper.readValue(body, MenuImageSyncRequest.class).toDto();
                requests.accept(request);
                // DB 커밋과 HTTP 응답 사이에 이미지 워커가 먼저 실행된 상황을 재현한다.
                worker.runOnce(request.requestId());
                ImageSyncResponseDto receipt = requests.response(request.requestId());
                if ("WAITING".equals(receipt.status())) {
                    if (!assets.callback(assets.assets(request.requestId()).get(0).key(), "DONE")) {
                        throw new IllegalStateException("Fixture callback lost");
                    }
                    worker.runOnce(request.requestId());
                    receipt = requests.response(request.requestId());
                }
                byte[] response = mapper.writeValueAsBytes(store ? StoreImageSyncResponse.from(receipt)
                    : MenuImageSyncResponse.from(receipt));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(202, response.length);
                exchange.getResponseBody().write(response);
            } catch (Exception failure) {
                probeFailure.set(failure);
                exchange.sendResponseHeaders(500, -1);
            }
        }
    }

    private void runBatch(Path output, int port) throws Exception {
        Path root = Path.of("..").toAbsolutePath().normalize();
        ProcessBuilder command = new ProcessBuilder(root.resolve(".venv/bin/python").toString(),
            "dataops/experiments/local-throughput/verify_image_dispatch.py", "--output", output.toString(), "--image-port", Integer.toString(port));
        command.directory(root.toFile()).inheritIO();
        command.environment().put("DATAOPS_EXPERIMENT_IMAGE_KEY", KEY);
        Process process = command.start();
        try {
            assertThat(process.waitFor(150, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as("배치 검증 로그: %s", output).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private UUID requestFor(JdbcTemplate serving, int storeId) {
        return serving.queryForObject("SELECT request_id FROM menu_image_sync_request WHERE target_type='STORE' AND store_id=?",
            UUID.class, storeId);
    }

    private String imageKey(JdbcTemplate serving, int storeId) {
        return serving.queryForObject("SELECT aws_key FROM store_image_file WHERE store_id=?", String.class, storeId);
    }

    private List<Map<String, Object>> otherRequests(JdbcTemplate serving, UUID failedRequest) {
        return serving.queryForList("SELECT request_id,status,attempts,updated_at FROM menu_image_sync_request WHERE request_id<>? ORDER BY request_id", failedRequest);
    }
}
