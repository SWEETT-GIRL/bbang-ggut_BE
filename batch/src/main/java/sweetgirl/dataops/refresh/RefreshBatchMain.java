package sweetgirl.dataops.refresh;

import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class RefreshBatchMain {
    private static final Logger log = LoggerFactory.getLogger(RefreshBatchMain.class);

    private RefreshBatchMain() {}

    public static void main(String[] args) {
        int exitCode = 1;
        try {
            RefreshOptions options = RefreshOptions.parse(args);
            DataSource source = new DriverManagerDataSource(required("DATAOPS_DB_URL"),
                required("DATAOPS_DB_USERNAME"), required("DATAOPS_DB_PASSWORD"));
            exitCode = new RefreshJobRunner().execute(options, source);
        } catch (Exception failure) {
            log.error("Refresh batch failed", failure);
        }
        System.exit(exitCode);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return value;
    }
}
