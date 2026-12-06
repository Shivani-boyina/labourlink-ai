import java.net.InetAddress;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** Approval-gated Render startup diagnostic. Independent of the application's datasource. */
public final class RenderNeonProbe {
    public static void main(String[] args) {
        String host = System.getenv("NEON_PROBE_HOST");
        String database = System.getenv("NEON_PROBE_DATABASE");
        String user = System.getenv("NEON_PROBE_USERNAME");
        String password = System.getenv("NEON_PROBE_PASSWORD");
        if (host == null || !host.matches("[a-z0-9.-]+\\.neon\\.tech")
                || database == null || !database.matches("[a-zA-Z0-9_]+") || user == null || password == null) {
            System.out.println("Neon readiness probe: missing or invalid configuration");
            System.exit(1);
        }
        try {
            InetAddress.getAllByName(host);
            var properties = new Properties();
            properties.setProperty("user", user);
            properties.setProperty("password", password);
            properties.setProperty("sslmode", "verify-full");
            properties.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
            properties.setProperty("connectTimeout", "10");
            properties.setProperty("socketTimeout", "10");
            try (var connection = DriverManager.getConnection("jdbc:postgresql://" + host + ":5432/" + database, properties);
                 var query = connection.createStatement()) {
                connection.setAutoCommit(false);
                query.execute("SET TRANSACTION READ ONLY");
                try (var result = query.executeQuery("SELECT current_database(), current_setting('transaction_read_only')")) {
                    if (!result.next() || !database.equals(result.getString(1)) || !"on".equals(result.getString(2))) {
                        throw new IllegalStateException();
                    }
                }
                connection.rollback();
            }
            System.out.println("Neon readiness probe: DNS, JDBC verify-full and read-only query passed");
        } catch (Exception error) {
            System.out.println("Neon readiness probe failed: " + error.getClass().getSimpleName()
                    + (error instanceof SQLException sql ? " SQLState=" + sql.getSQLState() : ""));
            System.exit(1);
        }
    }
}
