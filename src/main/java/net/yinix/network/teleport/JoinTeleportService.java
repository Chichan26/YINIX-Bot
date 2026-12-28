package net.yinix.network.teleport;

import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import net.yinix.network.storage.DatabaseManager;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.ConcurrentHashMap;

/** Step A only: delayed, observable lobby placement. */
public final class JoinTeleportService implements Listener {
    private final Plugin plugin;
    private final ConfigManager config;
    private final SchedulerUtil scheduler;
    private final MessageCatalog messages;
    private final DatabaseManager db;
    private final LocationRepository locations;
    private final Map<UUID, Long> debugUntil = new ConcurrentHashMap<>();
    private final Set<UUID> retried = ConcurrentHashMap.newKeySet();

    public JoinTeleportService(Plugin plugin, ConfigManager config, SchedulerUtil scheduler, MessageCatalog messages, DatabaseManager db, LocationRepository locations) {
        this.plugin = plugin; this.config = config; this.scheduler = scheduler; this.messages = messages; this.db = db; this.locations = locations;
        validateConfiguredWorlds();
    }

    @EventHandler public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (config.getBoolean("join-teleport.debug", true)) {
            debugUntil.put(player.getUniqueId(), System.currentTimeMillis() + 5000L);
            log(player, "JOIN initial");
        }
        if (!config.getBoolean("join-teleport.enabled", true)) return;
        long delay = Math.max(1L, config.getLong("join-teleport.delay-ticks", 20L));
        player.getScheduler().runDelayed(plugin, task -> scheduler.runAsync(() -> {
            LocationReadResult result = readSaved();
            scheduler.runEntity(player, () -> handleJoinResult(player, result, false), null);
        }), () -> {}, delay);
    }

    private void handleJoinResult(Player player, LocationReadResult result, boolean retry) {
        if (result.status() == LocationReadResult.Status.FOUND) { teleportToLobby(player, retry, result.location()); return; }
        if (result.status() == LocationReadResult.Status.NO_ROW) {
            plugin.getLogger().warning("No saved lobby location; using configured lobby world spawn.");
            teleportToLobby(player, retry, null); return;
        }
        if (result.status() == LocationReadResult.Status.WORLD_NOT_LOADED) {
            plugin.getLogger().warning("Saved lobby world is not loaded; join teleport skipped.");
            player.sendMessage(messages.minecraft("yinix.join-teleport-unavailable", Map.of())); return;
        }
        if (!retry && (result.status() == LocationReadResult.Status.DATABASE_ERROR || result.status() == LocationReadResult.Status.TIMEOUT)) {
            CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS).execute(() -> scheduler.runAsync(() -> {
                LocationReadResult second = readSaved();
                scheduler.runEntity(player, () -> handleJoinResult(player, second, true), null);
            }));
            return;
        }
        plugin.getLogger().warning("Lobby location read status=" + result.status() + "; using configured lobby world spawn.");
        teleportToLobby(player, retry, null);
    }

    private void teleportToLobby(Player player, boolean retry, Location saved) {
        if (!player.isOnline()) return;
        World world = Bukkit.getWorld(config.getString("worlds.lobby", "lobby"));
        if (world == null) {
            plugin.getLogger().warning("Configured lobby world does not exist: " + config.getString("worlds.lobby", "lobby"));
            scheduler.runEntity(player, () -> player.sendMessage(messages.minecraft("yinix.join-teleport-unavailable", Map.of())), null);
            return;
        }
        Location destination = saved != null ? saved : world.getSpawnLocation().clone();
        if (saved != null) {
            scheduler.runRegion(saved, () -> {
                if (safe(saved)) teleportToDestination(player, retry, saved);
                else teleportToDestination(player, retry, world.getSpawnLocation().clone());
            });
            return;
        }
        teleportToDestination(player, retry, destination);
    }

    private void teleportToDestination(Player player, boolean retry, Location destination) {
        if (!player.isOnline()) return;
        log(player, "YINIX scheduling lobby teleport to " + format(destination));
        player.teleportAsync(destination).whenComplete((success, error) -> {
            if (Boolean.TRUE.equals(success)) { log(player, "YINIX teleport completed at " + format(destination)); retried.remove(player.getUniqueId()); return; }
            if (!retry && retried.add(player.getUniqueId())) {
                player.getScheduler().runDelayed(plugin, task -> teleportToLobby(player, true, destination), () -> {}, 20L);
            } else {
                scheduler.runEntity(player, () -> player.sendMessage(messages.minecraft("yinix.join-teleport-unavailable", Map.of())), null);
            }
        });
    }

    private LocationReadResult readSaved() {
        long timeout = Math.max(100L, config.getLong("join-teleport.read-timeout-ms", 2000L));
        Future<LocationReadResult> future = CompletableFuture.completedFuture(locations.read("lobby"));
        try { return future.get(timeout, TimeUnit.MILLISECONDS); }
        catch (TimeoutException e) { future.cancel(true); plugin.getLogger().warning("Lobby location read timed out."); return LocationReadResult.of(LocationReadResult.Status.TIMEOUT); }
        catch (Exception e) { plugin.getLogger().warning("Lobby location database read failed: " + e.getClass().getSimpleName()); return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR); }
    }
    private LocationReadResult readSavedOnce() { try (var c=db.getConnection(); var q=c.prepareStatement("SELECT world,x,y,z,yaw,pitch FROM teleport_locations WHERE destination='lobby'")) { try(var r=q.executeQuery()){ if(!r.next()) return LocationReadResult.of(LocationReadResult.Status.NO_ROW); String worldName=r.getString(1); World w=Bukkit.getWorld(worldName); if(w==null) return LocationReadResult.of(LocationReadResult.Status.WORLD_NOT_LOADED); return LocationReadResult.found(new Location(w,r.getDouble(2),r.getDouble(3),r.getDouble(4),r.getFloat(5),r.getFloat(6))); } } catch(Exception e){ return LocationReadResult.of(LocationReadResult.Status.DATABASE_ERROR); } }
    private boolean safe(Location x){ return x.getWorld()!=null && x.getY()>x.getWorld().getMinHeight() && x.getBlock().getType().isAir() && x.clone().add(0,-1,0).getBlock().getType().isSolid(); }

    @EventHandler public void onTeleport(PlayerTeleportEvent event) {
        log(event.getPlayer(), "TELEPORT cause=" + event.getCause() + " from=" + format(event.getFrom()) + " to=" + format(event.getTo()));
    }

    @EventHandler public void onWorldChange(PlayerChangedWorldEvent event) {
        log(event.getPlayer(), "WORLD_CHANGE from=" + event.getFrom().getName() + " to=" + event.getPlayer().getWorld().getName());
    }

    private void log(Player player, String message) {
        if (!config.getBoolean("join-teleport.debug", true)) return;
        Long until = debugUntil.get(player.getUniqueId());
        if (until == null || until < System.currentTimeMillis()) { debugUntil.remove(player.getUniqueId()); return; }
        plugin.getLogger().info("[JoinDebug] player=" + player.getName() + " " + message);
    }

    private void validateConfiguredWorlds() {
        String lobby = config.getString("worlds.lobby", "lobby");
        String pvp = config.getString("worlds.pvp", "pvplobby");
        if (Bukkit.getWorld(lobby) == null) plugin.getLogger().warning("Configured lobby world does not exist at startup: " + lobby);
        if (Bukkit.getWorld(pvp) == null) plugin.getLogger().warning("Configured PvP world does not exist at startup: " + pvp);
        for (String world : config.getSurvivalWorlds()) if (Bukkit.getWorld(world) == null) plugin.getLogger().warning("Configured Survival world does not exist at startup: " + world);
    }

    private static String format(Location location) {
        if (location == null || location.getWorld() == null) return "<unavailable>";
        return location.getWorld().getName() + "@" + String.format(java.util.Locale.ROOT, "%.2f,%.2f,%.2f", location.getX(), location.getY(), location.getZ());
    }
}
