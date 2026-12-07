package com.labourlink.labourlinkai;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;

import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.env.MapPropertySource;

/** Proves the Windows named-pipe target before Spring can open its datasource. */
public final class TestDatabaseSafetyInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {
    private static final String PREFIX = "LabourLinkRestore_";
    private static final String SCHEMA = "labourlinkai_restore_check";
    private static final String DATABASE_USER = "step105_test";

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        try {
            if (System.getenv("LABOURLINK_PG_TEST_DIR") != null) {
                initializePostgresql(context);
                return;
            }
            String account = context.getEnvironment().matchesProfiles("release-browser")
                    ? "release_browser_runtime" : DATABASE_USER;
            String url = verifiedUrl(account);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("verifiedScratchDatasource", Map.of(
                    "spring.datasource.url", url,
                    "spring.datasource.username", account,
                    "spring.datasource.password", "",
                    "spring.jpa.hibernate.ddl-auto", "validate",
                    "spring.jpa.show-sql", false,
                    "spring.sql.init.mode", "never",
                    "JWT_SECRET", UUID.randomUUID().toString())));
        } catch (Exception failure) {
            throw new IllegalStateException("Refusing to start tests without a verified scratch database", failure);
        }
    }

    public static boolean databaseConfigured() {
        return System.getenv("LABOURLINK_PG_TEST_DIR") != null
                || java.util.Objects.toString(System.getenv("LABOURLINK_BATCH105_PIPE"), "")
                    .matches(PREFIX + "[a-f0-9]{32}");
    }

    private static synchronized void initializePostgresql(ConfigurableApplicationContext context) throws Exception {
        Path data = Path.of(System.getenv("LABOURLINK_PG_TEST_DIR")).toRealPath();
        Path target = Path.of("target").toRealPath();
        if (!data.getFileName().toString().equals("data") || !data.getParent().getParent().equals(target)
                || !data.getParent().getFileName().toString().matches("pg-rehearsal-[a-f0-9]{32}")) {
            throw new IllegalStateException("Expected a disposable PostgreSQL data directory");
        }
        int port = Integer.parseInt(System.getenv("LABOURLINK_PG_TEST_PORT"));
        if (port < 1024 || port > 65535) throw new IllegalStateException("Invalid scratch port");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/postgres?connectTimeout=3";
        String account = "labourlink_scratch";
        String password = System.getenv("LABOURLINK_PG_TEST_PASSWORD");
        if (password == null || !password.matches("[a-f0-9]{32}")) throw new IllegalStateException("Invalid scratch password");
        try (var connection = DriverManager.getConnection(url, account, password);
             var statement = connection.createStatement()) {
            boolean install;
            try (var identity = statement.executeQuery("SELECT current_setting('data_directory'), current_user, to_regclass('public.workers') IS NULL")) {
                if (!identity.next() || !Files.isSameFile(data, Path.of(identity.getString(1))) || !account.equals(identity.getString(2))) {
                    throw new IllegalStateException("Unexpected PostgreSQL instance");
                }
                install = identity.getBoolean(3);
            }
            if (install) {
                connection.setAutoCommit(false);
                String baseline = new ClassPathResource("db/postgresql/V001__baseline.sql").getContentAsString(StandardCharsets.UTF_8);
                statement.execute(baseline);
                connection.commit();
            }
        }
        context.getEnvironment().addActiveProfile("postgresql");
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("verifiedPostgresqlScratch", Map.of(
                "spring.datasource.url", url, "spring.datasource.username", account, "spring.datasource.password", password,
                "spring.jpa.hibernate.ddl-auto", "validate", "spring.sql.init.mode", "never",
                "spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", "TIMESTAMP",
                "JWT_SECRET", UUID.randomUUID().toString())));
    }

    private static String verifiedUrl(String account) throws Exception {
        String pipe = System.getenv("LABOURLINK_BATCH105_PIPE");
        if (pipe == null || !pipe.matches(PREFIX + "[a-f0-9]{32}")) {
            throw new IllegalStateException("Missing or invalid scratch pipe");
        }
        String runId = pipe.substring(PREFIX.length());
        Path root = Path.of(System.getenv("LOCALAPPDATA"), "LabourLinkAI", "RestoreVerification").toRealPath();
        Path run = root.resolve(runId).toRealPath();
        Path data = run.resolve("data").toRealPath();
        if (!run.equals(root.resolve(runId)) || !data.equals(run.resolve("data")) || !Files.isDirectory(data)) {
            throw new IllegalStateException("Unexpected scratch directory");
        }
        Path pidFile = run.resolve("server.pid").toRealPath();
        long serverPid = Long.parseLong(Files.readString(pidFile).strip());
        Path executable = Path.of("C:/Program Files/MySQL/MySQL Server 9.7/bin/mysqld.exe").toRealPath();
        ProcessHandle process = ProcessHandle.of(serverPid).orElseThrow();
        if (!Files.isSameFile(Path.of(process.info().command().orElseThrow()), executable)) {
            throw new IllegalStateException("Unexpected MySQL server executable");
        }
        String pipePath = URLEncoder.encode("\\\\.\\pipe\\" + pipe, StandardCharsets.UTF_8);
        String url = "jdbc:mysql://localhost/" + SCHEMA
                + "?socketFactory=com.mysql.cj.protocol.NamedPipeSocketFactory&sslMode=DISABLED"
                + "&connectTimeout=5000&path=" + pipePath;
        try (var connection = DriverManager.getConnection(url, account, "");
             var statement = connection.createStatement();
             var identity = statement.executeQuery("""
                     SELECT DATABASE(), @@datadir, @@socket, @@skip_networking, VERSION(), @@pid_file,
                         (SELECT COUNT(*) FROM information_schema.plugins WHERE plugin_name = 'mysqlx' AND plugin_status = 'ACTIVE')
                     """)) {
            if (!identity.next() || !SCHEMA.equals(identity.getString(1))
                    || !Files.isSameFile(Path.of(identity.getString(2)), data)
                    || !pipe.equalsIgnoreCase(identity.getString(3)) || !identity.getBoolean(4)
                    || !identity.getString(5).startsWith("9.7.")
                    || !Files.isSameFile(Path.of(identity.getString(6)), pidFile) || identity.getInt(7) != 0) {
                throw new IllegalStateException("JDBC reached an unexpected MySQL instance");
            }
        }
        return url;
    }
}
