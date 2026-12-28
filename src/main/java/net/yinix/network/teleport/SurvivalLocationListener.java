package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Location;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

public final class SurvivalLocationListener implements Listener {
    private final Plugin plugin;
    private final DatabaseManager database;
    private final SchedulerUtil scheduler;
    private final ConfigManager config;
    private final ConcurrentHashMap<UUID, Location> lastSurvival = new ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<UUID, String> lastPeriodic = new java.util.concurrent.ConcurrentHashMap<>();
    private ScheduledTask periodicTask;

    public SurvivalLocationListener(Plugin plugin, DatabaseManager database,
                                    SchedulerUtil scheduler, ConfigManager config) {
        this.plugin = plugin;
        this.database = database;
        this.scheduler = scheduler;
        this.config = config;
        plugin.getLogger().info("Survival worlds: " + config.getSurvivalWorlds());
    }

    public void start() {
        long seconds = config.getLong("survival-save.interval-seconds", 15);
        if (seconds <= 0) { plugin.getLogger().info("Survival periodic save disabled"); return; }
        long ticks = Math.max(20L, seconds * 20L);
        periodicTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin, task -> periodicSave(), ticks, ticks);
        plugin.getLogger().info("Survival periodic save every " + seconds + " seconds");
    }

    public void stop() {
        if (periodicTask != null) { periodicTask.cancel(); periodicTask = null; }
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
        if (from.getWorld() != null && to != null && to.getWorld() != null
                && !from.getWorld().equals(to.getWorld())) {
            plugin.getLogger().info("Survival listener: teleport uuid=" + event.getPlayer().getUniqueId()
                    + " from=" + from.getWorld().getName() + " to=" + to.getWorld().getName()
                    + " fromIsSurvival=" + config.getSurvivalWorlds().contains(from.getWorld().getName()));
        }
        if (from.getWorld() == null || to == null || to.getWorld() == null
                || from.getWorld().equals(to.getWorld())
                || !config.getSurvivalWorlds().contains(from.getWorld().getName())) return;
        save(event.getPlayer(), from);
        lastSurvival.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Location to = event.getTo();
        Location from = event.getFrom();
        if (to == null || (to.getBlockX() == from.getBlockX() && to.getBlockY() == from.getBlockY() && to.getBlockZ() == from.getBlockZ())) return;
        if (to.getWorld() != null && config.getSurvivalWorlds().contains(to.getWorld().getName())) lastSurvival.put(event.getPlayer().getUniqueId(), to.clone());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        plugin.getLogger().info("Survival listener: worldchange uuid=" + event.getPlayer().getUniqueId()
                + " from=" + event.getFrom().getName() + " hasTracked="
                + lastSurvival.containsKey(event.getPlayer().getUniqueId()));
        Location last = lastSurvival.remove(event.getPlayer().getUniqueId());
        if (last != null && last.getWorld() != null && last.getWorld().getName().equals(event.getFrom().getName()) && config.getSurvivalWorlds().contains(last.getWorld().getName())) save(event.getPlayer(), last);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastPeriodic.remove(event.getPlayer().getUniqueId());
        Player player = event.getPlayer();
        plugin.getLogger().info("Survival listener: quit uuid=" + player.getUniqueId()
                + " world=" + player.getWorld().getName() + " isSurvival="
                + config.getSurvivalWorlds().contains(player.getWorld().getName()));
        Location last = lastSurvival.remove(player.getUniqueId());
        if (player.getWorld() != null && config.getSurvivalWorlds().contains(player.getWorld().getName()))
            save(player, player.getLocation());
        else if (last != null && last.getWorld() != null && config.getSurvivalWorlds().contains(last.getWorld().getName())) save(player, last);
    }

    private void save(Player player, Location location) {
        save(player, location, false);
    }

    private void save(Player player, Location location, boolean quiet) {
        UUID uuid = player.getUniqueId();
        String world = location.getWorld().getName();
        double x = location.getX(), y = location.getY(), z = location.getZ();
        float yaw = location.getYaw(), pitch = location.getPitch();
        if (!quiet) plugin.getLogger().info("Survival listener: saving uuid=" + uuid + " world=" + world);
        scheduler.runAsync(() -> {
            try (Connection connection = database.getConnection();
                 PreparedStatement statement = connection.prepareStatement(
                         "INSERT INTO survival_locations(mc_uuid,world,x,y,z,yaw,pitch,saved_at) VALUES(?,?,?,?,?,?,?,?) "
                                 + "ON CONFLICT(mc_uuid) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,"
                                 + "yaw=excluded.yaw,pitch=excluded.pitch,saved_at=excluded.saved_at")) {
                statement.setString(1, uuid.toString());
                statement.setString(2, world);
                statement.setDouble(3, x);
                statement.setDouble(4, y);
                statement.setDouble(5, z);
                statement.setFloat(6, yaw);
                statement.setFloat(7, pitch);
                statement.setLong(8, System.currentTimeMillis());
                statement.executeUpdate();
                if (!quiet) plugin.getLogger().info("Survival location saved: uuid=" + uuid + " world=" + world);
            } catch (Exception error) {
                plugin.getLogger().warning("Survival location save failed: uuid=" + uuid
                        + " world=" + world + " error=" + error.getClass().getSimpleName());
            }
        });
    }

    // Call on the player's own thread.
    public void saveIfInSurvival(Player player) {
        if (config.getSurvivalWorlds().contains(player.getWorld().getName()))
            save(player, player.getLocation(), true);
    }
}
