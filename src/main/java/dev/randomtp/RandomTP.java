package dev.randomtp;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class RandomTP extends JavaPlugin implements Listener, CommandExecutor {

    /** Blocks that are never OK to stand on, or have as feet/head blocks. */
    private static final Set<Material> UNSAFE = EnumSet.of(
            Material.LAVA, Material.WATER, Material.BUBBLE_COLUMN,
            Material.FIRE, Material.SOUL_FIRE,
            Material.CAMPFIRE, Material.SOUL_CAMPFIRE,
            Material.MAGMA_BLOCK, Material.CACTUS,
            Material.POWDER_SNOW, Material.SWEET_BERRY_BUSH,
            Material.COBWEB, Material.WITHER_ROSE,
            Material.POINTED_DRIPSTONE, Material.TNT
    );

    private final Map<UUID, Long> lastHit = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastRtp = new ConcurrentHashMap<>();
    private final Set<UUID> searching = ConcurrentHashMap.newKeySet();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        var cmd = getCommand("rtp");
        if (cmd != null) cmd.setExecutor(this);
    }

    // ---------------------------------------------------------------- combat

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;

        // Only count hits from other players (melee or projectiles they shot)
        Player attacker = null;
        if (event.getDamager() instanceof Player p) {
            attacker = p;
        } else if (event.getDamager() instanceof Projectile proj && proj.getShooter() instanceof Player p) {
            attacker = p;
        }

        if (attacker != null && !attacker.getUniqueId().equals(victim.getUniqueId())) {
            lastHit.put(victim.getUniqueId(), System.currentTimeMillis());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        lastHit.remove(event.getPlayer().getUniqueId());
        searching.remove(event.getPlayer().getUniqueId());
        // lastRtp is kept on purpose so logging out doesn't reset the cooldown
    }

    private boolean inCombat(Player player) {
        Long last = lastHit.get(player.getUniqueId());
        if (last == null) return false;
        long window = getConfig().getLong("combat-seconds", 30) * 1000L;
        return System.currentTimeMillis() - last < window;
    }

    /** Seconds left on the rtp cooldown, or 0 if the player can rtp. */
    private long cooldownLeft(Player player) {
        Long last = lastRtp.get(player.getUniqueId());
        if (last == null) return 0;
        long window = getConfig().getLong("cooldown-seconds", 600) * 1000L;
        long left = window - (System.currentTimeMillis() - last);
        return left > 0 ? (left + 999) / 1000 : 0;
    }

    private void sendCooldown(Player player, long seconds) {
        String time = (seconds / 60) + "m " + (seconds % 60) + "s";
        String text = getConfig().getString("messages.cooldown", "&cWait %time% before using /rtp again.")
                .replace("%time%", time);
        player.sendMessage(color(text));
    }

    // --------------------------------------------------------------- command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Only players can use /rtp.");
            return true;
        }

        if (inCombat(player)) {
            msg(player, "combat");
            return true;
        }

        if (!player.hasPermission("randomtp.bypass")) {
            long left = cooldownLeft(player);
            if (left > 0) {
                sendCooldown(player, left);
                return true;
            }
        }

        World world = player.getWorld();
        if (world.getEnvironment() != World.Environment.NORMAL) {
            msg(player, "wrong-world");
            return true;
        }

        if (!searching.add(player.getUniqueId())) {
            msg(player, "busy");
            return true;
        }

        msg(player, "searching");
        tryLocation(player, world, getConfig().getInt("max-attempts", 40));
        return true;
    }

    // ------------------------------------------------------------- searching

    private void tryLocation(Player player, World world, int attemptsLeft) {
        if (!player.isOnline()) {
            searching.remove(player.getUniqueId());
            return;
        }
        if (attemptsLeft <= 0) {
            searching.remove(player.getUniqueId());
            msg(player, "failed");
            return;
        }

        WorldBorder border = world.getWorldBorder();
        Location center = border.getCenter();

        double borderRadius = border.getSize() / 2.0 - 2.0;
        double maxRadius = Math.min(getConfig().getDouble("max-radius", 10000), borderRadius);
        double minRadius = Math.min(getConfig().getDouble("min-radius", 100), maxRadius);

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        // Uniform pick inside the ring between min and max radius
        double angle = rng.nextDouble(0, Math.PI * 2);
        double dist = Math.sqrt(rng.nextDouble(minRadius * minRadius, maxRadius * maxRadius + 1));
        int x = (int) Math.floor(center.getX() + Math.cos(angle) * dist);
        int z = (int) Math.floor(center.getZ() + Math.sin(angle) * dist);

        if (!border.isInside(new Location(world, x + 0.5, 64, z + 0.5))) {
            tryLocation(player, world, attemptsLeft - 1);
            return;
        }

        world.getChunkAtAsync(x >> 4, z >> 4).thenAccept(chunk ->
                Bukkit.getScheduler().runTask(this, () -> {
                    Location safe = findSafe(world, x, z);
                    if (safe == null) {
                        tryLocation(player, world, attemptsLeft - 1);
                        return;
                    }
                    finish(player, safe);
                }));
    }

    private void finish(Player player, Location safe) {
        searching.remove(player.getUniqueId());
        if (!player.isOnline()) return;

        // Re-check: player may have been hit while we were searching
        if (inCombat(player)) {
            msg(player, "combat");
            return;
        }

        player.teleportAsync(safe).thenAccept(ok -> {
            if (ok) {
                lastRtp.put(player.getUniqueId(), System.currentTimeMillis());
                String text = getConfig().getString("messages.success", "&aTeleported!")
                        .replace("%x%", String.valueOf(safe.getBlockX()))
                        .replace("%y%", String.valueOf(safe.getBlockY()))
                        .replace("%z%", String.valueOf(safe.getBlockZ()));
                player.sendMessage(color(text));
            } else {
                msg(player, "failed");
            }
        });
    }

    /** Returns a safe standing location at x/z, or null if the spot is unsafe. */
    private Location findSafe(World world, int x, int z) {
        int groundY = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if (groundY <= world.getMinHeight() || groundY >= world.getMaxHeight() - 3) return null;

        Block ground = world.getBlockAt(x, groundY, z);
        Block feet = ground.getRelative(BlockFace.UP);
        Block head = feet.getRelative(BlockFace.UP);

        // Must stand on a real solid block (water/lava are not solid)
        if (!ground.getType().isSolid() || ground.isLiquid()) return null;
        if (UNSAFE.contains(ground.getType())) return null;

        if (!isClear(feet) || !isClear(head)) return null;

        // Don't land right next to lava / fire
        for (BlockFace face : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) {
            Material beside = feet.getRelative(face).getType();
            Material besideGround = ground.getRelative(face).getType();
            if (beside == Material.LAVA || besideGround == Material.LAVA
                    || beside == Material.FIRE || beside == Material.SOUL_FIRE) {
                return null;
            }
        }

        Location loc = new Location(world, x + 0.5, feet.getY(), z + 0.5);
        if (!world.getWorldBorder().isInside(loc)) return null;
        return loc;
    }

    private boolean isClear(Block block) {
        return block.isPassable() && !block.isLiquid() && !UNSAFE.contains(block.getType());
    }

    // --------------------------------------------------------------- helpers

    private void msg(Player player, String key) {
        player.sendMessage(color(getConfig().getString("messages." + key, key)));
    }

    private static String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s);
    }
}
