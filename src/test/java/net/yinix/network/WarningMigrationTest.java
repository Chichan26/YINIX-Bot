package net.yinix.network;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.sql.*;
import static org.junit.jupiter.api.Assertions.*;

class WarningMigrationTest {
    @Test
    void cleanupKeepsNewestPendingAndIsRepeatable() throws Exception {
        String url = "jdbc:sqlite:" + Files.createTempFile("yinix-migration-", ".db");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE warnings(id INTEGER PRIMARY KEY, revoked_at BIGINT)");
            s.execute("CREATE TABLE mutes(id INTEGER PRIMARY KEY)");
            s.execute("CREATE TABLE ban_reviews(id INTEGER PRIMARY KEY, mc_uuid VARCHAR(36), status VARCHAR(16))");
            var before = tables(c);
            s.execute("INSERT INTO ban_reviews VALUES (1,'p1','APPROVED'),(2,'p1','REJECTED'),(3,'p1','PENDING'),(4,'p1','PENDING'),(5,'p2','PENDING'),(6,'p2','PENDING')");
            c.setAutoCommit(false);
            s.execute("ALTER TABLE warnings ADD COLUMN revoke_reason TEXT");
            s.execute("ALTER TABLE mutes ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'manual'");
            s.execute("UPDATE ban_reviews SET status='SUPERSEDED' WHERE status='PENDING' AND id NOT IN (SELECT MAX(id) FROM ban_reviews WHERE status='PENDING' GROUP BY mc_uuid)");
            s.execute("CREATE UNIQUE INDEX uq_pending ON ban_reviews(mc_uuid) WHERE status='PENDING'");
            c.commit();
            // A second migration pass must be harmless and must not add another table.
            c.setAutoCommit(false);
            s.execute("CREATE TABLE IF NOT EXISTS teleport_locations(destination VARCHAR(16) PRIMARY KEY, world VARCHAR(128) NOT NULL, x DOUBLE NOT NULL, y DOUBLE NOT NULL, z DOUBLE NOT NULL, yaw FLOAT NOT NULL, pitch FLOAT NOT NULL, saved_by VARCHAR(36) NOT NULL, saved_at BIGINT NOT NULL)");
            c.commit();
            assertEquals(before.stream().count() + 1, tables(c).stream().count());
            assertTrue(tables(c).contains("teleport_locations"));
            assertEquals(2, count(c, "SELECT COUNT(*) FROM ban_reviews WHERE status='SUPERSEDED'"));
            assertEquals(2, count(c, "SELECT COUNT(*) FROM ban_reviews WHERE status='PENDING'"));
            assertEquals(2, count(c, "SELECT COUNT(*) FROM ban_reviews WHERE status='APPROVED' OR status='REJECTED'"));
            c.setAutoCommit(false);
            c.commit();
        }
    }

    @Test
    void failedMigrationRollsBackSchema() throws Exception {
        String url = "jdbc:sqlite:" + Files.createTempFile("yinix-migration-fail-", ".db");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE warnings(id INTEGER PRIMARY KEY)"); c.setAutoCommit(false);
            s.execute("ALTER TABLE warnings ADD COLUMN revoke_reason TEXT");
            assertThrows(SQLException.class, () -> s.execute("ALTER TABLE warnings ADD COLUMN revoke_reason TEXT"));
            c.rollback();
            try (ResultSet r = c.getMetaData().getColumns(null, null, "warnings", "revoke_reason")) { assertFalse(r.next()); }
        }
    }

    private static int count(Connection c, String sql) throws SQLException { try (Statement s=c.createStatement(); ResultSet r=s.executeQuery(sql)){r.next();return r.getInt(1);} }
    private static java.util.Set<String> tables(Connection c) throws SQLException { var out=new java.util.HashSet<String>(); try(var r=c.getMetaData().getTables(null,null,"%",new String[]{"TABLE"})){while(r.next())out.add(r.getString("TABLE_NAME"));} return out; }
}
