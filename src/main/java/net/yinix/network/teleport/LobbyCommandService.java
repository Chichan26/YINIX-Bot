package net.yinix.network.teleport;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.SchedulerUtil;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.storage.DatabaseManager;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

public final class LobbyCommandService implements CommandExecutor, TabCompleter, Listener {
    private final DatabaseManager db;
    private final SchedulerUtil scheduler;
    private final MessageCatalog msg;
    private final ConfigManager config;
    private final LocationRepository locations;
    private final Logger logger;
    private final SurvivalLocationListener survivalLocations;
    private final Plugin plugin;
    private final TeleportEffects effects;
    private final Cache<UUID, Long> cooldown = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(10))
            .maximumSize(2000)
            .build();
    private final Map<UUID, Countdown> countdowns = new ConcurrentHashMap<>();

    private static final class Countdown {
        ScheduledTask task;
        final String world;
        final int x, y, z;
        int elapsed;
        Countdown(String world, int x, int y, int z) { this.world = world; this.x = x; this.y = y; this.z = z; }
    }

    public LobbyCommandService(DatabaseManager db, SchedulerUtil scheduler, MessageCatalog msg,
                               ConfigManager config, LocationRepository locations, Logger logger,
                               SurvivalLocationListener survivalLocations, Plugin plugin, TeleportEffects effects) {
        this.db = db;
        this.scheduler = scheduler;
        this.msg = msg;
        this.config = config;
        this.locations = locations;
        this.logger = logger;
        this.survivalLocations = survivalLocations;
        this.plugin = plugin;
        this.effects = effects;
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String l, String[] a) {
        if (c.getName().equalsIgnoreCase("setlobby")) {
            return set(s, a);
        }
        if (!(s instanceof Player p)) {
            s.sendMessage(msg.minecraft("teleport.players-only", Map.of()));
            return true;
        }
        if (!p.hasPermission("yinix.lobby")) {
            p.sendMessage(msg.minecraft("common.no-permission", Map.of()));
            return true;
        }
        survivalLocations.saveIfInSurvival(p);
        Countdown existing = countdowns.remove(p.getUniqueId());
        if (existing != null) {
            if (existing.task != null) existing.task.cancel();
            p.sendMessage(msg.minecraft("teleport.countdown-cancelled-again", Map.of()));
            effects.cancelled(p);
            return true;
        }
        long countdownSeconds = config.getLong("teleport.lobby-countdown-seconds", 5);
        if (countdownSeconds > 0 && config.getSurvivalWorlds().contains(p.getWorld().getName())
                && !p.hasPermission("yinix.lobby.bypass-countdown")) {
            Countdown cd = new Countdown(p.getWorld().getName(), p.getLocation().getBlockX(), p.getLocation().getBlockY(), p.getLocation().getBlockZ());
            countdowns.put(p.getUniqueId(), cd);
            long total = countdownSeconds * 20;
            cd.task = p.getScheduler().runAtFixedRate(plugin, task -> {
                if (!p.isOnline()) { countdowns.remove(p.getUniqueId(), cd); task.cancel(); return; }
                if (!p.getWorld().getName().equals(cd.world) || p.getLocation().getBlockX() != cd.x
                        || p.getLocation().getBlockY() != cd.y || p.getLocation().getBlockZ() != cd.z) {
                    countdowns.remove(p.getUniqueId(), cd);
                    task.cancel();
                    p.sendMessage(msg.minecraft("teleport.countdown-cancelled-move", Map.of()));
                    effects.cancelled(p);
                    return;
                }
                cd.elapsed += 5;
                if (cd.elapsed % 20 == 0) showCountdown(p, cd.elapsed, total);
                effects.countdownTick(p, cd.elapsed, (int) total);
                if (cd.elapsed >= total) {
                    countdowns.remove(p.getUniqueId(), cd);
                    task.cancel();
                    beginTeleport(p);
                }
            }, () -> countdowns.remove(p.getUniqueId(), cd), 5L, 5L);
            showCountdown(p, 0, total);
            return true;
        }
        beginTeleport(p);
        return true;
    }

    private void beginTeleport(Player p) {
        long wait = config.getLong("teleport.lobby-cooldown-seconds", 3);
        long now = System.currentTimeMillis();
        Long last = cooldown.getIfPresent(p.getUniqueId());
        if (last != null && now - last < wait * 1000) {
            p.sendMessage(msg.minecraft("teleport.cooldown",
                    Map.of("seconds", Long.toString((wait * 1000 - (now - last) + 999) / 1000))));
            return;
        }
        cooldown.put(p.getUniqueId(), now);
        readAndTeleport(p, false);
    }

    private void showCountdown(Player p, int elapsedTicks, long totalTicks) {
        try {
            long remaining = Math.max(0, (long) Math.ceil((totalTicks - elapsedTicks) / 20.0));
            String[] bar = effects.progressBar(elapsedTicks, (int) totalTicks);
            p.sendActionBar(msg.minecraftBody("teleport.countdown-actionbar",
                    Map.of("filled", bar[0], "empty", bar[1], "seconds", Long.toString(remaining))));
            if (config.getBoolean("teleport-effects.titles.enabled", true)) {
                p.showTitle(net.kyori.adventure.title.Title.title(
                        msg.minecraftBody("teleport.countdown-title", Map.of("seconds", Long.toString(remaining))),
                        msg.minecraftBody("teleport.countdown-subtitle", Map.of()),
                        net.kyori.adventure.title.Title.Times.times(Duration.ZERO, Duration.ofMillis(1200), Duration.ofMillis(100))));
            }
        } catch (Exception e) {
            logger.warning("Teleport countdown display failed: " + e.getClass().getSimpleName());
        }
    }

    private void showArrival(Player p, String key) {
        try {
            if (config.getBoolean("teleport-effects.titles.enabled", true)) {
                p.showTitle(net.kyori.adventure.title.Title.title(
                        msg.minecraftBody("teleport.arrive-" + key + "-title", Map.of()),
                        msg.minecraftBody("teleport.arrive-" + key + "-subtitle", Map.of()),
                        net.kyori.adventure.title.Title.Times.times(Duration.ofMillis(300), Duration.ofMillis(2000), Duration.ofMillis(600))));
            }
        } catch (Exception e) {
            logger.warning("Teleport arrival title failed: " + e.getClass().getSimpleName());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || e.getFinalDamage() <= 0) return;
        Countdown cd = countdowns.remove(p.getUniqueId());
        if (cd != null) {
            if (cd.task != null) cd.task.cancel();
            p.sendMessage(msg.minecraft("teleport.countdown-cancelled-damage", Map.of()));
            effects.cancelled(p);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Countdown cd = countdowns.remove(e.getPlayer().getUniqueId());
        if (cd != null && cd.task != null) cd.task.cancel();
    }

    private void readAndTeleport(Player p, boolean retried) {
        scheduler.runAsync(() -> {
            if (!p.isOnline()) return;
            LocationReadResult r = locations.read("lobby");
            if (!p.isOnline()) return;
            if (!retried && (r.status() == LocationReadResult.Status.DATABASE_ERROR
                    || r.status() == LocationReadResult.Status.TIMEOUT)) {
                CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS)
                        .execute(() -> readAndTeleport(p, true));
                return;
            }
            scheduler.runEntity(p, () -> {
                if (!p.isOnline()) return;
                if (r.status() != LocationReadResult.Status.FOUND) {
                    String key = switch (r.status()) {
                        case NO_ROW -> "teleport.lobby-no-location";
                        case WORLD_NOT_LOADED -> "teleport.lobby-world-unloaded";
                        default -> "teleport.lobby-read-failed";
                    };
                    logger.warning("Lobby teleport unavailable: status=" + r.status().name());
                    p.sendMessage(msg.minecraft(key, Map.of()));
                    return;
                }
                Location x = r.location();
                scheduler.runRegion(x, () -> {
                    boolean ok = NetworkTeleportService.isSafe(x);
                    scheduler.runEntity(p, () -> {
                        if (p.isOnline() && ok) {
                            effects.departure(p);
                            p.teleportAsync(x).thenAccept(done -> {
                                if (done) {
                                    p.getScheduler().run(plugin, t -> {
                                        effects.arrival(p);
                                        showArrival(p, "lobby");
                                    }, null);
                                }
                            });
                        } else if (p.isOnline()) {
                            p.sendMessage(msg.minecraft("teleport.unavailable", Map.of()));
                        }
                    }, null);
                });
            }, null);
        });
    }

    private boolean set(CommandSender s, String[] a) {
        if (!s.hasPermission("yinix.setlobby")) {
            s.sendMessage(msg.minecraft("teleport.no-permission", Map.of()));
            return true;
        }
        if (!(s instanceof Player p)) {
            s.sendMessage(msg.minecraft("teleport.players-only", Map.of()));
            return true;
        }
        if (a.length < 1 || a.length > 2 || (!a[0].equalsIgnoreCase("lobby") && !a[0].equalsIgnoreCase("pvp"))) {
            s.sendMessage(msg.minecraft("teleport.setlobby-usage", Map.of()));
            return true;
        }
        if (a.length == 2 && !"confirm".equalsIgnoreCase(a[1])) {
            s.sendMessage(msg.minecraft("teleport.setlobby-usage", Map.of()));
            return true;
        }
        Location x = p.getLocation().clone();
        boolean safe = NetworkTeleportService.isSafe(x);
        if (!safe && a.length < 2) {
            s.sendMessage(msg.minecraft("teleport.unsafe-confirm", Map.of()));
            return true;
        }
        String dest = a[0].toLowerCase();
        String sql = "mariadb".equals(db.getDialect())
                ? "INSERT INTO teleport_locations(destination,world,x,y,z,yaw,pitch,saved_by,saved_at) VALUES(?,?,?,?,?,?,?,?,?) "
                  + "ON DUPLICATE KEY UPDATE world=VALUES(world),x=VALUES(x),y=VALUES(y),z=VALUES(z),yaw=VALUES(yaw),pitch=VALUES(pitch),saved_by=VALUES(saved_by),saved_at=VALUES(saved_at)"
                : "INSERT INTO teleport_locations(destination,world,x,y,z,yaw,pitch,saved_by,saved_at) VALUES(?,?,?,?,?,?,?,?,?) "
                  + "ON CONFLICT(destination) DO UPDATE SET world=excluded.world,x=excluded.x,y=excluded.y,z=excluded.z,yaw=excluded.yaw,pitch=excluded.pitch,saved_by=excluded.saved_by,saved_at=excluded.saved_at";
        scheduler.runAsync(() -> {
            try (Connection c = db.getConnection(); PreparedStatement q = c.prepareStatement(sql)) {
                q.setString(1, dest);
                q.setString(2, x.getWorld().getName());
                q.setDouble(3, x.getX());
                q.setDouble(4, x.getY());
                q.setDouble(5, x.getZ());
                q.setFloat(6, x.getYaw());
                q.setFloat(7, x.getPitch());
                q.setString(8, p.getUniqueId().toString());
                q.setLong(9, System.currentTimeMillis());
                q.executeUpdate();
                String note = "lobby".equals(dest) ? " Run /setspawn at the same place if Essentials /spawn should match." : "";
                if (!safe) {
                    note += " Warning: this location looks unsafe; verify it before use.";
                }
                String finalNote = note;
                scheduler.runEntity(p, () -> p.sendMessage(msg.minecraft("teleport.setlobby-success",
                        Map.of("destination", dest, "note", finalNote))), null);
            } catch (Exception e) {
                logger.warning("Failed to save teleport location '" + dest + "': " + e.getMessage());
                scheduler.runEntity(p, () -> p.sendMessage(msg.minecraft("teleport.database-error", Map.of())), null);
            }
        });
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] args) {
        if (c.getName().equalsIgnoreCase("setlobby") && args.length == 1) {
            return List.of("lobby", "pvp").stream().filter(opt -> opt.startsWith(args[0].toLowerCase())).toList();
        }
        return List.of();
    }
}
