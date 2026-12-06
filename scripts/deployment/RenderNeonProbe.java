import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;

public final class RenderNeonProbe {
    private static final int POSTGRES_PORT = 5432;
    private static final String DATABASE = "neondb";
    private static final int TIMEOUT_SECONDS = 5;

    public static void main(String[] args) throws Exception {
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

        String stage = "dns";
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
            options.setProperty("gssEncMode", "disable");
            options.setProperty("connectTimeout", Integer.toString(TIMEOUT_SECONDS));
            options.setProperty("socketTimeout", Integer.toString(TIMEOUT_SECONDS));
            options.setProperty("loginTimeout", Integer.toString(TIMEOUT_SECONDS + 1));
            try (var connection = DriverManager.getConnection(
                    "jdbc:postgresql://" + host + ":" + POSTGRES_PORT + "/" + DATABASE, options)) {
                System.out.println("Neon probe passed stage=jdbc tls=verify-full");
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
            System.out.println("Neon probe failed stage=" + stage + " reason=" + failureReason(failure));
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

    private static String failureReason(Exception failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof UnknownHostException) {
                return "unknown_host";
            }
            if (cause instanceof SSLException) {
                return "tls";
            }
            if (cause instanceof SocketTimeoutException || cause instanceof TimeoutException
                    || cause instanceof SQLTimeoutException) {
                return "timeout";
            }
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.startsWith("28")) {
                    return "authentication";
                }
            }
        }
        return "check_failed";
    }
}
