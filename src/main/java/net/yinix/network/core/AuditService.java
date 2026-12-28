package net.yinix.network.core;

import net.yinix.network.storage.DatabaseManager;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Records all administrative and security-relevant actions asynchronously to audit_log.
 */
public final class AuditService {
    private static final String INSERT_SQL =
            "INSERT INTO audit_log (actor_uuid, actor_name, source, action, target, details, created_at) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?)";

    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final Logger logger;

    public AuditService(DatabaseManager db, SchedulerUtil scheduler, Logger logger) {
        this.db = db;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    public void logAsync(String actorUuid, String actorName, String source, String action, String target, String details) {
        long now = Instant.now().toEpochMilli();
        scheduler.runAsync(() -> {
            try (Connection conn = db.getConnection();
                 PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
                ps.setString(1, actorUuid);
                ps.setString(2, actorName);
                ps.setString(3, source);
                ps.setString(4, action);
                ps.setString(5, target);
                ps.setString(6, details);
                ps.setLong(7, now);
                ps.executeUpdate();
            } catch (SQLException e) {
                logger.log(Level.WARNING, "Failed to write audit_log entry for action " + action, e);
            }
        });
    }
}
