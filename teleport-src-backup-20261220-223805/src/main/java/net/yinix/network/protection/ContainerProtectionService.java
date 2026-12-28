package net.yinix.network.protection;

import net.yinix.network.core.AuditService;
import net.yinix.network.moderation.ModerationService;
import net.yinix.network.messages.MessageCatalog;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.TileState;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.ChestBoat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.minecart.StorageMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.vehicle.VehicleCreateEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 7: Folia-safe Container Protection using Block/Entity PDC (works even if DB is offline).
 * Hoppers are public, but cannot pull from private containers unless placed by owner/trusted.
 * Containers with no recorded owner are not protected. Protects chest minecarts & chest boats.
 */
public final class ContainerProtectionService implements Listener, CommandExecutor {
    private static final BlockFace[] HORIZONTAL = {
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private final NamespacedKey keyOwner;
    private final NamespacedKey keyMode;
    private final NamespacedKey keyTrust;
    private final NamespacedKey keyHopperPlacer;

    private final ModerationService moderation;
    private final AuditService audit;
    private final MessageCatalog messages;

    private final Set<UUID> staffOverride = ConcurrentHashMap.newKeySet();
    private final Map<UUID, List<Long>> theftAttempts = new ConcurrentHashMap<>();

    public ContainerProtectionService(Plugin plugin, ModerationService moderation, AuditService audit, MessageCatalog messages) {
        this.keyOwner = new NamespacedKey(plugin, "owner");
        this.keyMode = new NamespacedKey(plugin, "mode");
        this.keyTrust = new NamespacedKey(plugin, "trust");
        this.keyHopperPlacer = new NamespacedKey(plugin, "hopper_placer");
        this.moderation = moderation;
        this.audit = audit;
        this.messages = messages;
    }

    public static boolean isProtectedContainerType(Material mat) {
        if (mat == Material.FURNACE || mat == Material.BLAST_FURNACE || mat == Material.SMOKER || mat == Material.HOPPER) {
            return false;
        }
        if (mat == Material.CHEST || mat == Material.TRAPPED_CHEST || mat == Material.BARREL
                || mat == Material.DISPENSER || mat == Material.DROPPER) {
            return true;
        }
        return mat.name().endsWith("SHULKER_BOX");
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        Player player = event.getPlayer();
        Material type = block.getType();

        if (type == Material.HOPPER && block.getState() instanceof TileState ts) {
            ts.getPersistentDataContainer().set(keyHopperPlacer, PersistentDataType.STRING, player.getUniqueId().toString());
            ts.update();
            return;
        }

        if (!isProtectedContainerType(type)) return;

        // Double-chest merge guard
        if (type == Material.CHEST || type == Material.TRAPPED_CHEST) {
            for (BlockFace face : HORIZONTAL) {
                Block adj = block.getRelative(face);
                if (adj.getType() == type && !canAccess(adj, player.getUniqueId())) {
                    event.setCancelled(true);
                    player.sendMessage(messages.minecraft("container.merge-denied", Map.of()));
                    return;
                }
            }
        }

        if (block.getState() instanceof TileState ts) {
            PersistentDataContainer pdc = ts.getPersistentDataContainer();
            ItemStack hand = event.getItemInHand();
            if (hand.hasItemMeta() && hand.getItemMeta().getPersistentDataContainer().has(keyOwner, PersistentDataType.STRING)) {
                PersistentDataContainer itemPdc = hand.getItemMeta().getPersistentDataContainer();
                pdc.set(keyOwner, PersistentDataType.STRING, itemPdc.get(keyOwner, PersistentDataType.STRING));
                pdc.set(keyMode, PersistentDataType.STRING,
                        itemPdc.getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE"));
                String trust = itemPdc.get(keyTrust, PersistentDataType.STRING);
                if (trust != null) pdc.set(keyTrust, PersistentDataType.STRING, trust);
            } else {
                pdc.set(keyOwner, PersistentDataType.STRING, player.getUniqueId().toString());
                pdc.set(keyMode, PersistentDataType.STRING, "PRIVATE");
            }
            ts.update();
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getClickedBlock() == null) return;
        Block block = event.getClickedBlock();
        if (!isProtectedContainerType(block.getType())) return;
        Player player = event.getPlayer();
        if (staffOverride.contains(player.getUniqueId())) return;

        if (!canAccess(block, player.getUniqueId())) {
            event.setCancelled(true);
            recordTheftAttempt(player);
            player.sendMessage(messages.minecraft("container.private", Map.of()));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        if (!isProtectedContainerType(block.getType())) return;
        Player player = event.getPlayer();

        if (!staffOverride.contains(player.getUniqueId()) && !canAccess(block, player.getUniqueId())) {
            event.setCancelled(true);
            recordTheftAttempt(player);
            player.sendMessage(messages.minecraft("container.break-denied", Map.of()));
            return;
        }

        // Preserve Shulker Box ownership on drop
        if (block.getType().name().endsWith("SHULKER_BOX") && block.getState() instanceof TileState ts) {
            PersistentDataContainer pdc = ts.getPersistentDataContainer();
            String owner = pdc.get(keyOwner, PersistentDataType.STRING);
            if (owner != null) {
                event.setDropItems(false);
                ItemStack drop = new ItemStack(block.getType());
                var meta = drop.getItemMeta();
                if (meta instanceof BlockStateMeta bsm) {
                    bsm.setBlockState(ts);
                }
                meta.getPersistentDataContainer().set(keyOwner, PersistentDataType.STRING, owner);
                meta.getPersistentDataContainer().set(keyMode, PersistentDataType.STRING,
                        pdc.getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE"));
                String trust = pdc.get(keyTrust, PersistentDataType.STRING);
                if (trust != null) meta.getPersistentDataContainer().set(keyTrust, PersistentDataType.STRING, trust);
                drop.setItemMeta(meta);
                block.getWorld().dropItemNaturally(block.getLocation(), drop);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHopperMove(InventoryMoveItemEvent event) {
        if (!(event.getSource().getHolder() instanceof BlockInventoryHolder srcHolder)) return;
        Block srcBlock = srcHolder.getBlock();
        if (!isProtectedContainerType(srcBlock.getType())) return;
        if (!(srcBlock.getState() instanceof TileState srcTs)) return;

        String owner = srcTs.getPersistentDataContainer().get(keyOwner, PersistentDataType.STRING);
        if (owner == null) return; // Unowned containers are not protected
        String mode = srcTs.getPersistentDataContainer().getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE");
        if ("PUBLIC".equals(mode)) return;

        UUID hopperPlacer = null;
        if (event.getInitiator().getHolder() instanceof BlockInventoryHolder destHolder) {
            Block hBlock = destHolder.getBlock();
            if (hBlock.getState() instanceof TileState hTs) {
                String hp = hTs.getPersistentDataContainer().get(keyHopperPlacer, PersistentDataType.STRING);
                if (hp != null) hopperPlacer = UUID.fromString(hp);
            }
        }
        if (hopperPlacer == null || !canAccess(srcBlock, hopperPlacer)) {
            event.setCancelled(true);
        }
    }

    // Chest Minecarts & Chest Boats
    @EventHandler
    public void onVehicleCreate(VehicleCreateEvent event) {
        Entity v = event.getVehicle();
        if (!(v instanceof StorageMinecart) && !(v instanceof ChestBoat)) return;
        // Owner is assigned on first interaction if placed by player, or via nearby player
        v.getNearbyEntities(5, 5, 5).stream()
                .filter(e -> e instanceof Player)
                .map(e -> (Player) e)
                .findFirst()
                .ifPresent(p -> {
                    v.getPersistentDataContainer().set(keyOwner, PersistentDataType.STRING, p.getUniqueId().toString());
                    v.getPersistentDataContainer().set(keyMode, PersistentDataType.STRING, "PRIVATE");
                });
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityInteract(PlayerInteractEntityEvent event) {
        Entity e = event.getRightClicked();
        if (!(e instanceof StorageMinecart) && !(e instanceof ChestBoat)) return;
        if (staffOverride.contains(event.getPlayer().getUniqueId())) return;
        if (!canAccessPdc(e.getPersistentDataContainer(), event.getPlayer().getUniqueId())) {
            event.setCancelled(true);
            recordTheftAttempt(event.getPlayer());
            event.getPlayer().sendMessage(messages.minecraft("container.vehicle-private", Map.of()));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onVehicleDamage(VehicleDamageEvent event) {
        Entity v = event.getVehicle();
        if (!(v instanceof StorageMinecart) && !(v instanceof ChestBoat)) return;
        if (event.getAttacker() instanceof Player p && !staffOverride.contains(p.getUniqueId())) {
            if (!canAccessPdc(v.getPersistentDataContainer(), p.getUniqueId())) {
                event.setCancelled(true);
                recordTheftAttempt(p);
                p.sendMessage(messages.minecraft("container.vehicle-break-denied", Map.of()));
            }
        }
    }

    // Explosions, Pistons, Fire
    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().removeIf(this::hasOwner);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().removeIf(this::hasOwner);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        for (Block b : event.getBlocks()) {
            if (hasOwner(b)) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        for (Block b : event.getBlocks()) {
            if (hasOwner(b)) { event.setCancelled(true); return; }
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        if (hasOwner(event.getBlock())) event.setCancelled(true);
    }

    private boolean hasOwner(Block b) {
        if (!isProtectedContainerType(b.getType())) return false;
        if (!(b.getState() instanceof TileState ts)) return false;
        return ts.getPersistentDataContainer().has(keyOwner, PersistentDataType.STRING);
    }

    private boolean canAccess(Block b, UUID actor) {
        if (!(b.getState() instanceof TileState ts)) return true;
        return canAccessPdc(ts.getPersistentDataContainer(), actor);
    }

    private boolean canAccessPdc(PersistentDataContainer pdc, UUID actor) {
        String owner = pdc.get(keyOwner, PersistentDataType.STRING);
        if (owner == null) return true; // Unowned containers are not protected
        if ("PUBLIC".equals(pdc.getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE"))) return true;
        if (owner.equals(actor.toString())) return true;
        String trust = pdc.get(keyTrust, PersistentDataType.STRING);
        return trust != null && Arrays.asList(trust.split(",")).contains(actor.toString());
    }

    private void recordTheftAttempt(Player player) {
        long now = Instant.now().toEpochMilli();
        List<Long> list = theftAttempts.computeIfAbsent(player.getUniqueId(), k -> new ArrayList<>());
        synchronized (list) {
            list.removeIf(t -> now - t > 600_000L);
            list.add(now);
            if (list.size() >= 3) {
                list.clear();
                moderation.issueWarning(player.getUniqueId(), player.getName(), "THEFT",
                        "3 unauthorized container attempts in 10m", "Container theft attempt", "SYSTEM", false);
                player.sendMessage(messages.minecraft("container.theft-warning", Map.of()));
            }
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage(messages.minecraft("container.players-only", Map.of()));
            return true;
        }
        if (args.length == 0) {
            p.sendMessage(messages.minecraft("container.usage", Map.of()));
            return true;
        }
        if ("override".equalsIgnoreCase(args[0])) {
            if (!p.hasPermission("yinix.chest.override")) { p.sendMessage(messages.minecraft("container.no-permission", Map.of())); return true; }
            if (staffOverride.remove(p.getUniqueId())) p.sendMessage(messages.minecraft("container.override-disabled", Map.of()));
            else { staffOverride.add(p.getUniqueId()); p.sendMessage(messages.minecraft("container.override-enabled", Map.of())); }
            audit.logAsync(p.getUniqueId().toString(), p.getName(), "GAME", "CHEST_OVERRIDE_TOGGLE", "", "");
            return true;
        }

        Block target = p.getTargetBlockExact(5);
        if (target == null || !isProtectedContainerType(target.getType()) || !(target.getState() instanceof TileState ts)) {
            p.sendMessage(messages.minecraft("container.target-container", Map.of()));
            return true;
        }
        PersistentDataContainer pdc = ts.getPersistentDataContainer();
        String owner = pdc.get(keyOwner, PersistentDataType.STRING);
        if ("info".equalsIgnoreCase(args[0])) {
            String mode = pdc.getOrDefault(keyMode, PersistentDataType.STRING, "NONE");
            p.sendMessage(messages.minecraft("container.info", Map.of("owner", owner != null ? owner : "Unowned", "mode", mode)));
            return true;
        }
        if (owner == null || (!owner.equals(p.getUniqueId().toString()) && !staffOverride.contains(p.getUniqueId()))) {
            p.sendMessage(messages.minecraft("container.not-owner", Map.of()));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "public" -> { pdc.set(keyMode, PersistentDataType.STRING, "PUBLIC"); ts.update(); p.sendMessage(messages.minecraft("container.public", Map.of())); }
            case "private" -> { pdc.set(keyMode, PersistentDataType.STRING, "PRIVATE"); ts.update(); p.sendMessage(messages.minecraft("container.private-mode", Map.of())); }
            case "trust" -> {
                if (args.length < 2) { p.sendMessage(messages.minecraft("container.trust-usage", Map.of())); return true; }
                OfflinePlayer t = Bukkit.getOfflinePlayer(args[1]);
                String cur = pdc.getOrDefault(keyTrust, PersistentDataType.STRING, "");
                List<String> list = new ArrayList<>(cur.isEmpty() ? List.of() : Arrays.asList(cur.split(",")));
                if (!list.contains(t.getUniqueId().toString())) list.add(t.getUniqueId().toString());
                pdc.set(keyTrust, PersistentDataType.STRING, String.join(",", list));
                ts.update();
                p.sendMessage(messages.minecraft("container.trust-success", Map.of("player", args[1])));
            }
            case "untrust" -> {
                if (args.length < 2) { p.sendMessage(messages.minecraft("container.untrust-usage", Map.of())); return true; }
                OfflinePlayer t = Bukkit.getOfflinePlayer(args[1]);
                String cur = pdc.getOrDefault(keyTrust, PersistentDataType.STRING, "");
                List<String> list = new ArrayList<>(cur.isEmpty() ? List.of() : Arrays.asList(cur.split(",")));
                list.remove(t.getUniqueId().toString());
                pdc.set(keyTrust, PersistentDataType.STRING, String.join(",", list));
                ts.update();
                p.sendMessage(messages.minecraft("container.untrust-success", Map.of("player", args[1])));
            }
            default -> p.sendMessage(messages.minecraft("container.usage", Map.of()));
        }
        return true;
    }
}
