package pinnedsignal.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import pinnedsignal.support.IntegrationTestBase;

// 응답 없는 연결에서 쿼리가 영원히 기다리지 않도록 application.yml에 건 socketTimeout이 실제 연결에 들어가는지 본다.
class DataSourceSettingsTest extends IntegrationTestBase {

    @Autowired
    private DataSource dataSource;

    @Test
    void connectionsGiveUpOnAnUnansweredQuery() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.getNetworkTimeout()).isEqualTo(10_000);
        }
    }
}
