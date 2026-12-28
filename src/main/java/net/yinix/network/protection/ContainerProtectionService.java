package net.yinix.network.protection;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.yinix.network.config.ConfigManager;
import net.yinix.network.core.AuditService;
import net.yinix.network.messages.MessageCatalog;
import net.yinix.network.moderation.ModerationService;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.DoubleChest;
import org.bukkit.block.TileState;
import org.bukkit.block.data.type.Chest;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.ChestBoat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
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
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleCreateEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.inventory.BlockInventoryHolder;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Step 7: Folia-safe Container Protection using Block/Entity PDC (works even if DB is offline).
 * Hoppers are public, but cannot pull from private containers unless placed by owner/trusted.
 * Containers with no recorded owner are not protected. Protects chest minecarts & chest boats.
 */
public final class ContainerProtectionService implements Listener, CommandExecutor, TabCompleter {
    private static final BlockFace[] HORIZONTAL = {
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    private final NamespacedKey keyOwner;
    private final NamespacedKey keyMode;
    private final NamespacedKey keyTrust;
    private final NamespacedKey keyHopperPlacer;

    private final ConfigManager config;
    private final ModerationService moderation;
    private final AuditService audit;
    private final MessageCatalog messages;

    private final Set<UUID> staffOverride = ConcurrentHashMap.newKeySet();
    private final Cache<UUID, List<Long>> theftAttempts = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(30))
            .maximumSize(2000)
            .build();

    public ContainerProtectionService(Plugin plugin, ConfigManager config, ModerationService moderation,
                                      AuditService audit, MessageCatalog messages) {
        this.keyOwner = new NamespacedKey(plugin, "owner");
        this.keyMode = new NamespacedKey(plugin, "mode");
        this.keyTrust = new NamespacedKey(plugin, "trust");
        this.keyHopperPlacer = new NamespacedKey(plugin, "hopper_placer");
        this.config = config;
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

        // Double-chest merge guard & inherit existing chest mode/trust when merging own chest
        TileState mergeSource = null;
        if (type == Material.CHEST || type == Material.TRAPPED_CHEST) {
            for (BlockFace face : HORIZONTAL) {
                Block adj = block.getRelative(face);
                if (adj.getType() == type) {
                    if (!canAccessBlock(adj, player.getUniqueId())) {
                        event.setCancelled(true);
                        player.sendMessage(messages.minecraft("container.merge-denied", Map.of()));
                        return;
                    }
                    if (mergeSource == null && adj.getState() instanceof TileState adjTs
                            && adjTs.getPersistentDataContainer().has(keyOwner, PersistentDataType.STRING)) {
                        mergeSource = adjTs;
                    }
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
            } else if (mergeSource != null) {
                PersistentDataContainer srcPdc = mergeSource.getPersistentDataContainer();
                pdc.set(keyOwner, PersistentDataType.STRING, srcPdc.get(keyOwner, PersistentDataType.STRING));
                pdc.set(keyMode, PersistentDataType.STRING,
                        srcPdc.getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE"));
                String trust = srcPdc.get(keyTrust, PersistentDataType.STRING);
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
        if (event.getHand() != EquipmentSlot.HAND) return;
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

        // Preserve Shulker Box ownership on drop (skip in Creative mode)
        if (player.getGameMode() != GameMode.CREATIVE
                && block.getType().name().endsWith("SHULKER_BOX")
                && block.getState() instanceof TileState ts) {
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
        List<Block> sourceBlocks = resolveSourceBlocks(event.getSource().getHolder());
        if (sourceBlocks.isEmpty()) return;

        UUID hopperPlacer = resolveHopperPlacer(event.getInitiator().getHolder());
        for (Block srcBlock : sourceBlocks) {
            if (!isProtectedContainerType(srcBlock.getType())) continue;
            if (!(srcBlock.getState() instanceof TileState srcTs)) continue;
            String owner = srcTs.getPersistentDataContainer().get(keyOwner, PersistentDataType.STRING);
            if (owner == null) continue;
            String mode = srcTs.getPersistentDataContainer().getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE");
            if ("PUBLIC".equals(mode)) continue;
            if (hopperPlacer == null || !canAccessBlock(srcBlock, hopperPlacer)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    private List<Block> resolveSourceBlocks(InventoryHolder holder) {
        if (holder instanceof BlockInventoryHolder bih) {
            return List.of(bih.getBlock());
        }
        if (holder instanceof DoubleChest dc) {
            List<Block> blocks = new ArrayList<>(2);
            if (dc.getLeftSide() instanceof BlockInventoryHolder left) blocks.add(left.getBlock());
            if (dc.getRightSide() instanceof BlockInventoryHolder right) blocks.add(right.getBlock());
            return blocks;
        }
        return List.of();
    }

    private UUID resolveHopperPlacer(InventoryHolder holder) {
        if (holder instanceof BlockInventoryHolder destHolder) {
            Block hBlock = destHolder.getBlock();
            if (hBlock.getState() instanceof TileState hTs) {
                String hp = hTs.getPersistentDataContainer().get(keyHopperPlacer, PersistentDataType.STRING);
                if (hp != null) {
                    try { return UUID.fromString(hp); } catch (IllegalArgumentException ignored) {}
                }
            }
        }
        return null;
    }

    // Chest Minecarts & Chest Boats
    @EventHandler
    public void onVehicleCreate(VehicleCreateEvent event) {
        Entity v = event.getVehicle();
        if (!(v instanceof StorageMinecart) && !(v instanceof ChestBoat)) return;
        v.getNearbyEntities(5, 5, 5).stream()
                .filter(e -> e instanceof Player)
                .map(e -> (Player) e)
                .min(Comparator.comparingDouble(p -> p.getLocation().distanceSquared(v.getLocation())))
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
        PersistentDataContainer pdc = v.getPersistentDataContainer();
        String owner = pdc.get(keyOwner, PersistentDataType.STRING);
        if (owner == null || "PUBLIC".equals(pdc.getOrDefault(keyMode, PersistentDataType.STRING, "PRIVATE"))) return;

        Player actor = null;
        Entity attacker = event.getAttacker();
        if (attacker instanceof Player p) {
            actor = p;
        } else if (attacker instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            actor = p;
        }

        if (actor != null) {
            if (staffOverride.contains(actor.getUniqueId()) || canAccessPdc(pdc, actor.getUniqueId())) {
                return;
            }
            event.setCancelled(true);
            recordTheftAttempt(actor);
            actor.sendMessage(messages.minecraft("container.vehicle-break-denied", Map.of()));
        } else {
            // Block environmental / TNT / mob destruction of private storage vehicles
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        staffOverride.remove(event.getPlayer().getUniqueId());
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

    private List<Block> relatedChestBlocks(Block block) {
        if ((block.getType() == Material.CHEST || block.getType() == Material.TRAPPED_CHEST)
                && block.getBlockData() instanceof Chest chestData
                && chestData.getType() != Chest.Type.SINGLE) {
            BlockFace facing = chestData.getFacing();
            BlockFace side = switch (facing) {
                case NORTH -> chestData.getType() == Chest.Type.LEFT ? BlockFace.EAST : BlockFace.WEST;
                case SOUTH -> chestData.getType() == Chest.Type.LEFT ? BlockFace.WEST : BlockFace.EAST;
                case EAST -> chestData.getType() == Chest.Type.LEFT ? BlockFace.SOUTH : BlockFace.NORTH;
                case WEST -> chestData.getType() == Chest.Type.LEFT ? BlockFace.NORTH : BlockFace.SOUTH;
                default -> null;
            };
            if (side != null) {
                Block neighbor = block.getRelative(side);
                if (neighbor.getType() == block.getType()) {
                    return List.of(block, neighbor);
                }
            }
        }
        return List.of(block);
    }

    private boolean hasOwner(Block b) {
        if (!isProtectedContainerType(b.getType())) return false;
        for (Block part : relatedChestBlocks(b)) {
            if (part.getState() instanceof TileState ts
                    && ts.getPersistentDataContainer().has(keyOwner, PersistentDataType.STRING)) {
                return true;
            }
        }
        return false;
    }

    private boolean canAccess(Block b, UUID actor) {
        for (Block part : relatedChestBlocks(b)) {
            if (!canAccessBlock(part, actor)) return false;
        }
        return true;
    }

    private boolean canAccessBlock(Block b, UUID actor) {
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
        int threshold = Math.max(1, (int) config.getLong("protection.theft-attempt-threshold", 3));
        long windowMs = Math.max(10L, config.getLong("protection.theft-window-seconds", 600)) * 1000L;
        boolean muteOnStrike = config.getBoolean("protection.theft-mute-on-strike", false);

        List<Long> list = theftAttempts.get(player.getUniqueId(), k -> new ArrayList<>());
        synchronized (list) {
            list.removeIf(t -> now - t > windowMs);
            list.add(now);
            if (list.size() >= threshold) {
                list.clear();
                moderation.issueWarning(player.getUniqueId(), player.getName(), "THEFT",
                        threshold + " unauthorized container attempts", "Container theft attempt", "SYSTEM", muteOnStrike);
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
        List<Block> targets = relatedChestBlocks(target);
        PersistentDataContainer pdc = ts.getPersistentDataContainer();
        String owner = pdc.get(keyOwner, PersistentDataType.STRING);
        if ("info".equalsIgnoreCase(args[0])) {
            String mode = pdc.getOrDefault(keyMode, PersistentDataType.STRING, "NONE");
            String ownerLabel = owner != null ? formatUuidName(owner) : "Unowned";
            p.sendMessage(messages.minecraft("container.info", Map.of("owner", ownerLabel, "mode", mode)));
            String trust = pdc.getOrDefault(keyTrust, PersistentDataType.STRING, "");
            if (!trust.isBlank()) {
                String names = Arrays.stream(trust.split(","))
                        .filter(s -> !s.isBlank())
                        .map(this::formatUuidName)
                        .collect(Collectors.joining(", "));
                if (!names.isBlank()) {
                    p.sendMessage(messages.minecraft("container.trusted-list", Map.of("players", names)));
                }
            }
            return true;
        }
        if (owner == null || (!owner.equals(p.getUniqueId().toString()) && !staffOverride.contains(p.getUniqueId()))) {
            p.sendMessage(messages.minecraft("container.not-owner", Map.of()));
            return true;
        }
        switch (args[0].toLowerCase()) {
            case "public" -> {
                updateBlocks(targets, container -> container.set(keyMode, PersistentDataType.STRING, "PUBLIC"));
                p.sendMessage(messages.minecraft("container.public", Map.of()));
            }
            case "private" -> {
                updateBlocks(targets, container -> container.set(keyMode, PersistentDataType.STRING, "PRIVATE"));
                p.sendMessage(messages.minecraft("container.private-mode", Map.of()));
            }
            case "trust" -> {
                if (args.length < 2) { p.sendMessage(messages.minecraft("container.trust-usage", Map.of())); return true; }
                OfflinePlayer t = resolveCachedPlayer(args[1]);
                if (t == null) { p.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                String targetUuid = t.getUniqueId().toString();
                updateBlocks(targets, container -> {
                    String cur = container.getOrDefault(keyTrust, PersistentDataType.STRING, "");
                    List<String> list = new ArrayList<>(cur.isEmpty() ? List.of() : Arrays.asList(cur.split(",")));
                    if (!list.contains(targetUuid)) list.add(targetUuid);
                    container.set(keyTrust, PersistentDataType.STRING, String.join(",", list));
                });
                p.sendMessage(messages.minecraft("container.trust-success", Map.of("player", t.getName() != null ? t.getName() : args[1])));
            }
            case "untrust" -> {
                if (args.length < 2) { p.sendMessage(messages.minecraft("container.untrust-usage", Map.of())); return true; }
                OfflinePlayer t = resolveCachedPlayer(args[1]);
                if (t == null) { p.sendMessage(messages.minecraft("moderation.warn-unknown-player", Map.of())); return true; }
                String targetUuid = t.getUniqueId().toString();
                updateBlocks(targets, container -> {
                    String cur = container.getOrDefault(keyTrust, PersistentDataType.STRING, "");
                    List<String> list = new ArrayList<>(cur.isEmpty() ? List.of() : Arrays.asList(cur.split(",")));
                    list.remove(targetUuid);
                    container.set(keyTrust, PersistentDataType.STRING, String.join(",", list));
                });
                p.sendMessage(messages.minecraft("container.untrust-success", Map.of("player", t.getName() != null ? t.getName() : args[1])));
            }
            default -> p.sendMessage(messages.minecraft("container.usage", Map.of()));
        }
        return true;
    }

    private void updateBlocks(List<Block> blocks, java.util.function.Consumer<PersistentDataContainer> mutator) {
        for (Block b : blocks) {
            if (b.getState() instanceof TileState state) {
                mutator.accept(state.getPersistentDataContainer());
                state.update();
            }
        }
    }

    private OfflinePlayer resolveCachedPlayer(String input) {
        Player online = Bukkit.getPlayerExact(input);
        if (online != null) return online;
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(input);
        if (cached != null) return cached;
        if (input.startsWith(".")) {
            online = Bukkit.getPlayerExact(input.substring(1));
            if (online != null) return online;
            return Bukkit.getOfflinePlayerIfCached(input.substring(1));
        }
        return null;
    }

    private String formatUuidName(String uuidStr) {
        try {
            OfflinePlayer op = Bukkit.getOfflinePlayer(UUID.fromString(uuidStr));
            if (op.getName() != null && !op.getName().isBlank()) return op.getName();
        } catch (IllegalArgumentException ignored) {}
        return uuidStr;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            List<String> subs = new ArrayList<>(List.of("public", "private", "trust", "untrust", "info"));
            if (sender.hasPermission("yinix.chest.override")) subs.add("override");
            return subs.stream().filter(s -> s.startsWith(args[0].toLowerCase())).toList();
        }
        if (args.length == 2 && ("trust".equalsIgnoreCase(args[0]) || "untrust".equalsIgnoreCase(args[0]))) {
            return Bukkit.getOnlinePlayers().stream()
                    .map(Player::getName)
                    .filter(n -> n.toLowerCase().startsWith(args[1].toLowerCase()))
                    .toList();
        }
        return List.of();
    }
}
