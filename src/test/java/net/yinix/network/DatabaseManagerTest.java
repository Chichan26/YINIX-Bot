package net.yinix.network;

import net.yinix.network.storage.DatabaseManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseManagerTest {
    @TempDir
    Path tempDir;

    @Test
    void initializesSqliteAppliesMigrationsAndEnforcesSinglePendingReview() throws Exception {
        File dbFile = tempDir.resolve("yinix-test.db").toFile();
        DatabaseManager db = new DatabaseManager(Logger.getLogger("TestDB"));
        try {
            db.initSqlite(dbFile);
            assertTrue(db.isHealthy());
            assertEquals("sqlite", db.getDialect());

            try (Connection conn = db.getConnection()) {
                Set<String> tables = new HashSet<>();
                try (ResultSet rs = conn.getMetaData().getTables(null, null, "%", new String[]{"TABLE"})) {
                    while (rs.next()) tables.add(rs.getString("TABLE_NAME").toLowerCase());
                }
                assertTrue(tables.containsAll(Set.of(
                        "linked_accounts", "warnings", "mutes", "ban_reviews",
                        "ip_hashes", "alt_allowlist", "scheduled_announcements",
                        "audit_log", "teleport_locations", "survival_locations", "yuna_memory"
                )));

                // Insert one PENDING review; a second PENDING review for the same player must violate the partial unique index
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ban_reviews (mc_uuid, trigger_warning_id, evidence_json, status) VALUES (?, ?, ?, ?)")) {
                    ps.setString(1, "uuid-1");
                    ps.setLong(2, 1L);
                    ps.setString(3, "ev1");
                    ps.setString(4, "PENDING");
                    ps.executeUpdate();
                }
                assertThrows(SQLException.class, () -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO ban_reviews (mc_uuid, trigger_warning_id, evidence_json, status) VALUES (?, ?, ?, ?)")) {
                        ps.setString(1, "uuid-1");
                        ps.setLong(2, 2L);
                        ps.setString(3, "ev2");
                        ps.setString(4, "PENDING");
                        ps.executeUpdate();
                    }
                });

                // A REJECTED review for the same player is allowed alongside a PENDING one
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ban_reviews (mc_uuid, trigger_warning_id, evidence_json, status) VALUES (?, ?, ?, ?)")) {
                    ps.setString(1, "uuid-1");
                    ps.setLong(2, 3L);
                    ps.setString(3, "ev3");
                    ps.setString(4, "REJECTED");
                    assertEquals(1, ps.executeUpdate());
                }
            }
        } finally {
            db.close();
        }

        // Re-running initSqlite on an existing database must remain idempotent
        DatabaseManager reopened = new DatabaseManager(Logger.getLogger("TestDBReopen"));
        try {
            reopened.initSqlite(dbFile);
            assertTrue(reopened.isHealthy());
        } finally {
            reopened.close();
        }
    }
}
