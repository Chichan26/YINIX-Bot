package net.yinix.network.teleport;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class SurvivalLocationListener implements Listener {
    private final Plugin plugin;
    private final DatabaseManager database;
    private final SchedulerUtil scheduler;
    private final ConfigManager config;
    private final ConcurrentHashMap<UUID, Location> lastSurvival = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> lastPeriodic = new ConcurrentHashMap<>();
    private volatile ScheduledTask periodicTask;

    public SurvivalLocationListener(Plugin plugin, DatabaseManager database,
                                    SchedulerUtil scheduler, ConfigManager config) {
        this.plugin = plugin;
        this.database = database;
        this.scheduler = scheduler;
        this.config = config;
        plugin.getLogger().info("Survival worlds: " + config.getSurvivalWorlds());
    }

    public void start() {
        stop();
        long seconds = config.getLong("survival-save.interval-seconds", 15);
        if (seconds <= 0) {
            plugin.getLogger().info("Survival periodic save disabled");
            return;
        }
        long ticks = Math.max(20L, seconds * 20L);
        periodicTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> periodicSave(), ticks, ticks);
        plugin.getLogger().info("Survival periodic save every " + seconds + " seconds");
    }

    public void stop() {
        ScheduledTask current = periodicTask;
        if (current != null) {
            current.cancel();
            periodicTask = null;
        }
    }

    /** Synchronously flushes tracked Survival locations during plugin shutdown before DB closes. */
    public void flushOnDisable() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            try {
                if (player.getWorld() != null && config.getSurvivalWorlds().contains(player.getWorld().getName())) {
                    writeLocationSync(player.getUniqueId(), player.getLocation());
                    lastSurvival.remove(player.getUniqueId());
                }
            } catch (Exception ignored) {}
        }
        for (var entry : lastSurvival.entrySet()) {
            Location loc = entry.getValue();
            if (loc != null && loc.getWorld() != null && config.getSurvivalWorlds().contains(loc.getWorld().getName())) {
                writeLocationSync(entry.getKey(), loc);
            }
        }
        lastSurvival.clear();
        lastPeriodic.clear();
    }

    private void periodicSave() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            scheduler.runEntity(player, () -> {
                if (!player.isOnline()) return;
                if (!config.getSurvivalWorlds().contains(player.getWorld().getName())) return;
                Location l = player.getLocation();
                String key = l.getWorld().getName() + ":" + l.getBlockX() + ":" + l.getBlockY() + ":" + l.getBlockZ();
                if (key.equals(lastPeriodic.get(player.getUniqueId()))) return;
                lastPeriodic.put(player.getUniqueId(), key);
                save(player, l, true);
            }, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (from.getWorld() == null || to == null || to.getWorld() == null
                || from.getWorld().equals(to.getWorld())
                || !config.getSurvivalWorlds().contains(from.getWorld().getName())) return;
        debugLog("Survival listener: teleport uuid=" + event.getPlayer().getUniqueId()
                + " from=" + from.getWorld().getName() + " to=" + to.getWorld().getName());
        save(event.getPlayer(), from, false);
        lastSurvival.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Location to = event.getTo();
        Location from = event.getFrom();
        if (to == null || (to.getBlockX() == from.getBlockX() && to.getBlockY() == from.getBlockY() && to.getBlockZ() == from.getBlockZ())) return;
        if (to.getWorld() != null && config.getSurvivalWorlds().contains(to.getWorld().getName())) {
            lastSurvival.put(event.getPlayer().getUniqueId(), to.clone());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Location last = lastSurvival.remove(event.getPlayer().getUniqueId());
        if (last != null && last.getWorld() != null
                && last.getWorld().getName().equals(event.getFrom().getName())
                && config.getSurvivalWorlds().contains(last.getWorld().getName())) {
            debugLog("Survival listener: worldchange uuid=" + event.getPlayer().getUniqueId() + " from=" + event.getFrom().getName());
            save(event.getPlayer(), last, false);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastPeriodic.remove(event.getPlayer().getUniqueId());
        Player player = event.getPlayer();
        Location last = lastSurvival.remove(player.getUniqueId());
        if (player.getWorld() != null && config.getSurvivalWorlds().contains(player.getWorld().getName())) {
            save(player, player.getLocation(), false);
        } else if (last != null && last.getWorld() != null && config.getSurvivalWorlds().contains(last.getWorld().getName())) {
            save(player, last, false);
        }
    }

    private void save(Player player, Location location, boolean quiet) {
        UUID uuid = player.getUniqueId();
        Location snapshot = location.clone();
        if (!quiet) debugLog("Survival listener: saving uuid=" + uuid + " world=" + snapshot.getWorld().getName());
        scheduler.runAsync(() -> writeLocationSync(uuid, snapshot));
    }

    private void writeLocationSync(UUID uuid, Location location) {
        if (location.getWorld() == null) return;
        String world = location.getWorld().getName();
        String sql = "mariadb".equals(database.getDialect())
                ? "INSERT INTO survival_locations(mc_uuid,world,x,y,z,yaw,pitch,saved_at) VALUES(?,?,?,?,?,?,?,?) "
                  + "ON DUPLICATE KEY UPDATE world=VALUES(world),x=VALUES(x),y=VALUES(y),z=VALUES(z),yaw=VALUES(yaw),pitch=VALUES(pitch),saved_at=VALUES(saved_at)"
                : "INSERT INTO survival_locations(mc_uuid,world,x,y,z,yaw,pitch,saved_at) VALUES(?,?,?,?,?,?,?,?) "
                  + "ON CONFLICT(mc_uuid) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,yaw=excluded.yaw,pitch=excluded.pitch,saved_at=excluded.saved_at";
        try (Connection connection = database.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, world);
            statement.setDouble(3, location.getX());
            statement.setDouble(4, location.getY());
            statement.setDouble(5, location.getZ());
            statement.setFloat(6, location.getYaw());
            statement.setFloat(7, location.getPitch());
            statement.setLong(8, System.currentTimeMillis());
            statement.executeUpdate();
        } catch (Exception error) {
            plugin.getLogger().warning("Survival location save failed: uuid=" + uuid
                    + " world=" + world + " error=" + error.getClass().getSimpleName());
        }
    }

    private void debugLog(String message) {
        if (config.getBoolean("join-teleport.debug", false)) {
            plugin.getLogger().info(message);
        }
    }

    // Call on the player's own thread.
    public void saveIfInSurvival(Player player) {
        if (config.getSurvivalWorlds().contains(player.getWorld().getName())) {
            save(player, player.getLocation(), true);
        }
    }
}
