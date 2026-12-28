package net.yinix.network.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import net.yinix.network.config.ConfigManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Manages HikariCP connection pool (SQLite WAL default, MariaDB optional) and schema migrations.
 */
public final class DatabaseManager {
    private final Logger logger;
    private HikariDataSource dataSource;
    private String dialect = "sqlite";

    public DatabaseManager(Logger logger) {
        this.logger = logger;
    }

    public void init(ConfigManager config, File dataFolder) throws SQLException {
        HikariConfig hikari = new HikariConfig();
        String type = config.getDatabaseType();

        if ("mariadb".equalsIgnoreCase(type)) {
            this.dialect = "mariadb";
            String jdbcUrl = String.format("jdbc:mariadb://%s:%d/%s?useUnicode=true&characterEncoding=utf8",
                    config.getMariaHost(), config.getMariaPort(), config.getMariaDatabase());
            hikari.setJdbcUrl(jdbcUrl);
            hikari.setUsername(config.getMariaUsername());
            hikari.setPassword(config.getMariaPassword());
            hikari.setMaximumPoolSize(config.getMariaPoolSize());
            hikari.setDriverClassName("net.yinix.libs.mariadb.Driver");
            hikari.setPoolName("YINIX-DB");
            hikari.setConnectionTimeout(5000);
            this.dataSource = new HikariDataSource(hikari);
            runMigrations();
        } else {
            if (!dataFolder.exists() && !dataFolder.mkdirs()) {
                throw new SQLException("Failed to create plugin data folder: " + dataFolder);
            }
            initSqlite(new File(dataFolder, config.getSqliteFile()));
        }
    }

    public void initSqlite(File dbFile) throws SQLException {
        this.dialect = "sqlite";
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl("jdbc:sqlite:" + dbFile.getAbsolutePath());
        hikari.setMaximumPoolSize(1); // SQLite single-writer best practice
        hikari.setConnectionInitSql("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;");
        hikari.setDriverClassName("org.sqlite.JDBC");
        hikari.setPoolName("YINIX-DB");
        hikari.setConnectionTimeout(5000);
        this.dataSource = new HikariDataSource(hikari);
        runMigrations();
    }

    private void runMigrations() throws SQLException {
        String sql = loadResource("/db/migrations/V1__init.sql");
        if ("mariadb".equals(dialect)) {
            sql = sql.replace("INTEGER PRIMARY KEY AUTOINCREMENT", "BIGINT PRIMARY KEY AUTO_INCREMENT");
        }
        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                for (String statement : sql.split(";")) {
                    String trimmed = statement.trim();
                    if (!trimmed.isEmpty()) {
                        stmt.execute(trimmed);
                    }
                }
                if (!columnExists(conn, "warnings", "revoke_reason")) {
                    stmt.execute("ALTER TABLE warnings ADD COLUMN revoke_reason TEXT");
                }
                if (!columnExists(conn, "mutes", "source")) {
                    stmt.execute("ALTER TABLE mutes ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'manual'");
                }
                stmt.execute("CREATE TABLE IF NOT EXISTS teleport_locations (destination VARCHAR(16) PRIMARY KEY, world VARCHAR(128) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, saved_by VARCHAR(36) NOT NULL, saved_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS survival_locations (mc_uuid VARCHAR(36) PRIMARY KEY, world VARCHAR(128) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, saved_at BIGINT NOT NULL)");
                stmt.execute("CREATE TABLE IF NOT EXISTS yuna_memory (actor_key VARCHAR(64) PRIMARY KEY, history_json TEXT NOT NULL, updated_at BIGINT NOT NULL)");
                try (var dup = conn.prepareStatement("SELECT mc_uuid, MAX(id) keep_id FROM ban_reviews WHERE status='PENDING' GROUP BY mc_uuid HAVING COUNT(*) > 1");
                     var rows = dup.executeQuery()) {
                    int superseded = 0;
                    while (rows.next()) {
                        try (var mark = conn.prepareStatement("UPDATE ban_reviews SET status='SUPERSEDED' WHERE mc_uuid=? AND status='PENDING' AND id<>?")) {
                            mark.setString(1, rows.getString(1));
                            mark.setLong(2, rows.getLong(2));
                            superseded += mark.executeUpdate();
                        }
                    }
                    if (superseded > 0) {
                        logger.info("Warning migration marked " + superseded + " duplicate pending review(s) as SUPERSEDED.");
                    }
                }
                if ("mariadb".equals(dialect)) {
                    if (!columnExists(conn, "ban_reviews", "pending_mc_uuid")) {
                        try {
                            stmt.execute("ALTER TABLE ban_reviews ADD COLUMN pending_mc_uuid VARCHAR(36) AS (CASE WHEN status = 'PENDING' THEN mc_uuid ELSE NULL END) PERSISTENT");
                        } catch (SQLException unsupported) {
                            throw new SQLException("MariaDB cannot apply the generated-column pending-review uniqueness migration; upgrade MariaDB or migrate manually.", unsupported);
                        }
                    }
                    stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_pending_ban_review_player ON ban_reviews (pending_mc_uuid)");
                } else {
                    stmt.execute("DROP INDEX IF EXISTS uq_pending_ban_review_player");
                    stmt.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_pending_ban_review_player ON ban_reviews (mc_uuid) WHERE status = 'PENDING'");
                }
                conn.commit();
            } catch (SQLException failure) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackErr) {
                    failure.addSuppressed(rollbackErr);
                }
                logger.log(Level.SEVERE, "Database migration failed; transaction rolled back. Plugin cannot start safely.", failure);
                throw failure;
            }
        }
        logger.info("Database initialized (" + dialect + ") and migrations applied.");
    }

    private boolean columnExists(Connection conn, String table, String column) throws SQLException {
        try (var rs = conn.getMetaData().getColumns(null, null, table, column)) {
            return rs.next();
        }
    }

    private String loadResource(String path) throws SQLException {
        try (InputStream is = DatabaseManager.class.getResourceAsStream(path)) {
            if (is == null) {
                throw new SQLException("Missing migration resource: " + path);
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                return reader.lines().collect(Collectors.joining("\n"));
            }
        } catch (Exception e) {
            throw new SQLException("Failed to read migration " + path, e);
        }
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null) {
            throw new SQLException("DatabaseManager is not initialized.");
        }
        return dataSource.getConnection();
    }

    public boolean isHealthy() {
        if (dataSource == null || dataSource.isClosed()) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            return conn.isValid(2);
        } catch (SQLException e) {
            return false;
        }
    }

    public String getDialect() {
        return dialect;
    }

    public void close() {
        if (dataSource != null && !dataSource.isClosed()) {
            dataSource.close();
        }
    }
}
