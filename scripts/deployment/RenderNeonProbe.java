import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.postgresql.ssl.PGjdbcHostnameVerifier;

public final class RenderNeonProbe {
    private static final int POSTGRES_PORT = 5432;
    private static final String DATABASE = "neondb";
    private static final int TIMEOUT_SECONDS = 5;

    // pgJDBC can perform the login on a separate thread when loginTimeout is set.
    private static volatile String tlsOutcome = "not_verified";

    public static void main(String[] args) throws Exception {
        Logger.getLogger("org.postgresql").setLevel(Level.OFF);
        reportTrustStore();
        boolean passed = probe();
        if (args.length == 1 && "--serve".equals(args[0])) {
            int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "10000"));
            HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
            server.createContext("/healthz", exchange -> {
                try (exchange) {
                    boolean healthCheck = "/healthz".equals(exchange.getRequestURI().getPath())
                            && "GET".equals(exchange.getRequestMethod());
                    exchange.sendResponseHeaders(healthCheck ? 204 : 404, -1);
                }
            });
            server.start();
        } else {
            System.exit(passed ? 0 : 1);
        }
    }

    private static boolean probe() {
        String host = System.getenv("NEON_PROBE_HOST");
        String user = System.getenv("NEON_PROBE_USERNAME");
        String password = System.getenv("NEON_PROBE_PASSWORD");
        String database = System.getenv("NEON_PROBE_DATABASE");
        if (host == null || !host.matches("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*")
                || host.matches("[0-9.]+") || !DATABASE.equals(database)
                || user == null || user.isBlank() || password == null || password.isEmpty()) {
            System.out.println("Neon probe failed stage=configuration");
            return false;
        }

        if (!user.equals(user.strip()) || !password.equals(password.strip())
                || user.chars().anyMatch(Character::isISOControl)
                || password.chars().anyMatch(Character::isISOControl)) {
            System.out.println("Neon probe failed stage=configuration reason=credential_whitespace_or_control");
            return false;
        }

        String stage = "dns";
        long connectionStart = 0;
        long connectionMs = 0;
        boolean authenticated = false;
        try {
            InetAddress[] addresses = resolve(host);
            System.out.println("Neon probe passed stage=dns");
            stage = "tcp";
            connectTcp(addresses);
            System.out.println("Neon probe passed stage=tcp port=5432");

            stage = "jdbc";
            Properties options = new Properties();
            options.setProperty("user", user);
            options.setProperty("password", password);
            options.setProperty("sslmode", "verify-full");
            options.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
            options.setProperty("sslhostnameverifier", ObservedHostnameVerifier.class.getName());
            options.setProperty("gssEncMode", "disable");
            options.setProperty("connectTimeout", Integer.toString(TIMEOUT_SECONDS));
            options.setProperty("socketTimeout", Integer.toString(TIMEOUT_SECONDS));
            options.setProperty("loginTimeout", Integer.toString(TIMEOUT_SECONDS + 1));
            connectionStart = System.nanoTime();
            try (var connection = DriverManager.getConnection(
                    "jdbc:postgresql://" + host + ":" + POSTGRES_PORT + "/" + DATABASE, options)) {
                connectionMs = elapsedMillis(connectionStart);
                authenticated = true;
                System.out.println("Neon probe passed stage=jdbc sslmode=verify-full tls=" + tlsOutcome
                        + " authentication=verified connection_ms=" + connectionMs);
                stage = "sql";
                connection.setAutoCommit(false);
                try (var query = connection.createStatement()) {
                    query.setQueryTimeout(TIMEOUT_SECONDS);
                    query.execute("SET TRANSACTION READ ONLY");
                    try (var result = query.executeQuery("SELECT 1")) {
                        if (!result.next() || result.getInt(1) != 1 || result.next()) {
                            throw new IllegalStateException();
                        }
                    }
                    try (var result = query.executeQuery(
                            "SELECT current_database(), current_setting('transaction_read_only')")) {
                        if (!result.next() || !DATABASE.equals(result.getString(1))
                                || !"on".equals(result.getString(2)) || result.next()) {
                            throw new IllegalStateException();
                        }
                    }
                } finally {
                    connection.rollback();
                }
            }
            System.out.println("Neon probe passed stage=sql select_one=1 database=neondb read_only=on rolled_back=true");
            return true;
        } catch (Exception failure) {
            String reason = failureReason(failure);
            String tls = switch (reason) {
                case "tls_certificate", "tls_handshake" -> "failed";
                default -> tlsOutcome;
            };
            String auth = authenticated ? "verified"
                    : "authentication".equals(reason) ? "rejected" : "not_verified";
            long elapsed = authenticated ? connectionMs : connectionStart == 0 ? 0 : elapsedMillis(connectionStart);
            System.out.println("Neon probe failed stage=" + stage + " reason=" + reason
                    + " sqlstate=" + sqlState(failure) + " exception=" + failure.getClass().getSimpleName()
                    + " tls=" + tls + " authentication=" + auth + " connection_ms=" + elapsed);
            return false;
        }
    }

    private static InetAddress[] resolve(String host) throws Exception {
        ExecutorService resolver = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "neon-dns");
            thread.setDaemon(true);
            return thread;
        });
        try {
            return resolver.submit(() -> InetAddress.getAllByName(host)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } finally {
            resolver.shutdownNow();
        }
    }

    private static void connectTcp(InetAddress[] addresses) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        Exception lastFailure = new SocketTimeoutException();
        for (InetAddress address : addresses) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new SocketTimeoutException();
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, POSTGRES_PORT),
                        (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                return;
            } catch (java.io.IOException failure) {
                lastFailure = failure;
            }
        }
        throw lastFailure;
    }

    private static long elapsedMillis(long since) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since);
    }

    private static String sqlState(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[A-Z0-9]{5}")) {
                return sql.getSQLState();
            }
        }
        return "none";
    }

    private static String failureReason(Exception failure) {
        if ("hostname_mismatch".equals(tlsOutcome)) {
            return "tls_hostname_mismatch";
        }
        boolean sslFailure = false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException) {
                return "unknown_host";
            }
            if (cause instanceof CertificateException
                    || cause instanceof java.security.cert.CertPathBuilderException
                    || cause instanceof java.security.cert.CertPathValidatorException) {
                return "tls_certificate";
            }
            if (cause instanceof SSLException) {
                sslFailure = true;
            }
            if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException
                    || cause instanceof SQLTimeoutException) {
                return "timeout";
            }
            if (cause instanceof java.net.ConnectException) {
                return "connection_refused_or_unreachable";
            }
            if (cause instanceof SQLException sql) {
                // pgJDBC's login timer can report an SQL exception without a timeout cause.
                String message = sql.getMessage();
                if ("08001".equals(sql.getSQLState()) && message != null
                        && message.equalsIgnoreCase("Connection attempt timed out.")) {
                    return "login_timeout";
                }
            }
        }
        String state = sqlState(failure);
        if (state.startsWith("28")) {
            return "authentication";
        }
        return sslFailure ? "tls_handshake" : "other";
    }

    private static void reportTrustStore() {
        String source = System.getProperty("javax.net.ssl.trustStore") != null ? "configured"
                : Files.isRegularFile(Path.of(System.getProperty("java.home"), "lib", "security", "jssecacerts"))
                        ? "jssecacerts" : "cacerts";
        String issuerCount;
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init((KeyStore) null);
            int count = 0;
            for (var manager : factory.getTrustManagers()) {
                if (manager instanceof X509TrustManager x509) {
                    count += x509.getAcceptedIssuers().length;
                }
            }
            issuerCount = Integer.toString(count);
        } catch (java.security.GeneralSecurityException failure) {
            issuerCount = "unavailable";
        }
        System.out.println("Neon probe runtime java=" + Runtime.version() + " trust_store=" + source
                + " trusted_issuers=" + issuerCount);
    }

    public static final class ObservedHostnameVerifier implements HostnameVerifier {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            boolean verified = PGjdbcHostnameVerifier.INSTANCE.verify(hostname, session);
            tlsOutcome = verified ? "verified" : "hostname_mismatch";
            return verified;
        }
    }
}
