package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

public final class LocationRepository implements AutoCloseable {
    private final DatabaseManager db;
    private final ConfigManager cfg;
    private final Logger log;
    private final ExecutorService io = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "YINIX-location-io");
        t.setDaemon(true);
        return t;
    });
    private final Set<Future<?>> running = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    public LocationRepository(DatabaseManager db, ConfigManager cfg, Logger log) {
        this.db = db;
        this.cfg = cfg;
        this.log = log;
    }

    public LocationReadResult read(String key) {
        if (closed) {
            return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR);
        }
        long timeoutMs = Math.max(100, cfg.getLong("join-teleport.read-timeout-ms", 2000));
        Future<LocationReadResult> future = io.submit(() -> readOnce(key));
        running.add(future);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warning("Location read timed out for destination=" + key);
            return LocationReadResult.of(LocationReadResult.Status.TIMEOUT);
        } catch (Exception e) {
            log.warning("Location read failed for destination=" + key + ": " + e.getClass().getSimpleName());
            return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR);
        } finally {
            running.remove(future);
        }
    }

    private LocationReadResult readOnce(String key) {
        try (Connection c = db.getConnection();
             PreparedStatement q = c.prepareStatement(
                     "SELECT world, x, y, z, yaw, pitch FROM teleport_locations WHERE destination = ?")) {
            q.setString(1, key);
            try (ResultSet r = q.executeQuery()) {
                if (!r.next()) {
                    return LocationReadResult.of(LocationReadResult.Status.NO_ROW);
                }
                World world = Bukkit.getWorld(r.getString(1));
                if (world == null) {
                    return LocationReadResult.of(LocationReadResult.Status.WORLD_NOT_LOADED);
                }
                return LocationReadResult.found(new Location(
                        world, r.getDouble(2), r.getDouble(3), r.getDouble(4), r.getFloat(5), r.getFloat(6)));
            }
        } catch (Exception e) {
            return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR);
        }
    }

    @Override
    public void close() {
        closed = true;
        running.forEach(f -> f.cancel(true));
        running.clear();
        io.shutdownNow();
    }
}
