package dev.khangplaymusic.bedrockguard;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Anti-cheat for Bedrock players (Geyser). Gives them GuardAC's bypass permission so the
 * Java anti-cheat stops false-flagging them, then runs Bedrock-tolerant checks instead.
 */
public final class BedrockGuard extends JavaPlugin implements Listener {

    private final Map<UUID, Data> data = new ConcurrentHashMap<>();
    private final Map<UUID, PermissionAttachment> attachments = new ConcurrentHashMap<>();
    private final MiniMessage mm = MiniMessage.miniMessage();

    // Geyser / Floodgate API (looked up by reflection so neither is a hard dependency)
    private Object geyserApi; private Method geyserIsBedrock;
    private Object floodgateApi; private Method floodgateIsBedrock;

    // settings
    private List<String> exemptPerms;
    private String namePrefix;
    private long graceJoin, graceTeleport, graceVelocity;
    private boolean speedOn, flyOn, reachOn, cpsOn, speedSetback, flySetback, reachCancel, cpsCancel, punishOn;
    private double maxBps, iceMult, speedBonus, maxReach, vlSpeed, vlFly, vlReach, vlCps, vlDecay, punishAt;
    private int speedWindows, maxHover, maxCps;
    private String alertFormat, punishCmd;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        hookApis();
        getServer().getPluginManager().registerEvents(this, this);
        for (Player p : Bukkit.getOnlinePlayers()) setup(p);   // works after a PlugMan load too
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, t -> {
            for (Data d : data.values()) d.vl = Math.max(0, d.vl - vlDecay);
        }, 200L, 200L);
        getLogger().info("Bedrock detection: " + (geyserApi != null ? "Geyser API" : "")
                + (floodgateApi != null ? " Floodgate API" : "")
                + (namePrefix.isEmpty() ? "" : " name prefix '" + namePrefix + "'")
                + (geyserApi == null && floodgateApi == null && namePrefix.isEmpty() ? "NONE (no Bedrock players will be detected!)" : ""));
    }

    @Override
    public void onDisable() {
        for (Map.Entry<UUID, PermissionAttachment> e : attachments.entrySet()) {
            try { e.getValue().remove(); } catch (Exception ignored) { }
        }
        attachments.clear();
    }

    private void loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();
        exemptPerms = c.getStringList("exempt-permissions");
        namePrefix = c.getString("bedrock-name-prefix", "");
        graceJoin = (long) (c.getDouble("grace.join", 4) * 1000);
        graceTeleport = (long) (c.getDouble("grace.teleport", 2) * 1000);
        graceVelocity = (long) (c.getDouble("grace.velocity", 2) * 1000);
        speedOn = c.getBoolean("checks.speed.enabled", true);
        maxBps = c.getDouble("checks.speed.max-bps", 9.5);
        iceMult = c.getDouble("checks.speed.ice-multiplier", 2.2);
        speedBonus = c.getDouble("checks.speed.speed-effect-bonus", 0.2);
        speedWindows = c.getInt("checks.speed.windows-before-flag", 2);
        vlSpeed = c.getDouble("checks.speed.vl", 2);
        speedSetback = c.getBoolean("checks.speed.setback", true);
        flyOn = c.getBoolean("checks.fly.enabled", true);
        maxHover = c.getInt("checks.fly.max-hover-moves", 30);
        vlFly = c.getDouble("checks.fly.vl", 3);
        flySetback = c.getBoolean("checks.fly.setback", true);
        reachOn = c.getBoolean("checks.reach.enabled", true);
        maxReach = c.getDouble("checks.reach.max-reach", 5.2);
        vlReach = c.getDouble("checks.reach.vl", 2);
        reachCancel = c.getBoolean("checks.reach.cancel-hit", true);
        cpsOn = c.getBoolean("checks.autoclicker.enabled", true);
        maxCps = c.getInt("checks.autoclicker.max-cps", 16);
        vlCps = c.getDouble("checks.autoclicker.vl", 1);
        cpsCancel = c.getBoolean("checks.autoclicker.cancel-hit", true);
        vlDecay = c.getDouble("vl-decay", 1.0);
        alertFormat = c.getString("alerts.format", "[BedrockGuard] {player} failed {check} ({info}) [VL {vl}]");
        punishOn = c.getBoolean("punish.enabled", false);
        punishAt = c.getDouble("punish.threshold", 60);
        punishCmd = c.getString("punish.command", "kick {player} [BedrockGuard] Unfair advantage detected");
    }

    private void hookApis() {
        try {
            Class<?> cls = Class.forName("org.geysermc.geyser.api.GeyserApi");
            geyserApi = cls.getMethod("api").invoke(null);
            geyserIsBedrock = cls.getMethod("isBedrockPlayer", UUID.class);
        } catch (Throwable ignored) { geyserApi = null; }
        try {
            Class<?> cls = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            floodgateApi = cls.getMethod("getInstance").invoke(null);
            floodgateIsBedrock = cls.getMethod("isFloodgatePlayer", UUID.class);
        } catch (Throwable ignored) { floodgateApi = null; }
    }

    boolean isBedrock(Player p) {
        try {
            if (floodgateApi != null && (boolean) floodgateIsBedrock.invoke(floodgateApi, p.getUniqueId())) return true;
        } catch (Throwable ignored) { }
        try {
            if (geyserApi != null && (boolean) geyserIsBedrock.invoke(geyserApi, p.getUniqueId())) return true;
        } catch (Throwable ignored) { }
        return !namePrefix.isEmpty() && p.getName().startsWith(namePrefix);
    }

    // ------------------------------------------------------------------ join / quit

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent e) {
        setup(e.getPlayer());
    }

    private void setup(Player p) {
        if (!isBedrock(p)) return;
        PermissionAttachment att = p.addAttachment(this);
        for (String perm : exemptPerms) att.setPermission(perm, true);
        PermissionAttachment old = attachments.put(p.getUniqueId(), att);
        if (old != null) try { old.remove(); } catch (Exception ignored) { }
        Data d = new Data();
        d.graceUntil = System.currentTimeMillis() + graceJoin;
        d.lastGood = p.getLocation();
        data.put(p.getUniqueId(), d);
        getLogger().info(p.getName() + " is a Bedrock player: GuardAC bypassed, BedrockGuard checks active.");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        data.remove(id);
        PermissionAttachment att = attachments.remove(id);
        if (att != null) try { att.remove(); } catch (Exception ignored) { }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.grace(graceTeleport);
        d.lastGood = e.getTo();
        d.resetMovement();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d == null) return;
        d.grace(graceTeleport);
        d.lastGood = e.getRespawnLocation();
        d.resetMovement();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVelocity(PlayerVelocityEvent e) {
        Data d = data.get(e.getPlayer().getUniqueId());
        if (d != null) d.grace(graceVelocity);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamaged(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p) {
            Data d = data.get(p.getUniqueId());
            var cause = e.getCause();
            if (d != null && (cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                    || cause == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION)) d.grace(graceVelocity * 2);
        }
    }

    // ------------------------------------------------------------------ movement checks

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Data d = data.get(p.getUniqueId());
        if (d == null) return;
        Location from = e.getFrom(), to = e.getTo();
        if (from.getWorld() != to.getWorld()) { d.resetMovement(); return; }

        long now = System.currentTimeMillis();
        boolean exempt = now < d.graceUntil || movementExempt(p);

        Block feet = to.getBlock();
        boolean onIce = touches(to, Tag.ICE) || feet.getRelative(0, -1, 0).getType().name().contains("ICE");
        if (onIce) d.lastIce = now;

        boolean grounded = nearSolid(to);
        if (grounded && !exempt) d.lastGood = to.clone();

        // ---- speed: horizontal distance summed over 1-second windows
        if (speedOn) {
            double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
            d.windowDist += Math.sqrt(dx * dx + dz * dz);
            if (exempt) d.windowExempt = true;
            if (now - d.windowStart >= 1000) {
                double secs = (now - d.windowStart) / 1000.0;
                double bps = d.windowDist / secs;
                double limit = maxBps;
                PotionEffect sp = p.getPotionEffect(PotionEffectType.SPEED);
                if (sp != null) limit *= 1 + speedBonus * (sp.getAmplifier() + 1);
                if (now - d.lastIce < 2000) limit *= iceMult;
                if (!d.windowExempt && secs < 3 && bps > limit) {
                    if (++d.fastWindows >= speedWindows) {
                        flag(p, d, "Speed", String.format(Locale.ROOT, "%.1f/%.1f b/s", bps, limit), vlSpeed);
                        if (speedSetback) setback(p, d);
                        d.fastWindows = 0;
                    }
                } else d.fastWindows = 0;
                d.windowStart = now;
                d.windowDist = 0;
                d.windowExempt = false;
            }
        }

        // ---- fly: staying in the air without falling, nowhere near a block
        if (flyOn) {
            double dy = to.getY() - from.getY();
            if (exempt || grounded || nearClimbOrFluid(to)) {
                d.hoverMoves = 0;
            } else if (dy > -0.03) {
                if (++d.hoverMoves > maxHover) {
                    flag(p, d, "Fly", String.format(Locale.ROOT, "%d air moves, dy %.2f", d.hoverMoves, dy), vlFly);
                    if (flySetback) setback(p, d);
                    d.hoverMoves = 0;
                }
            } else if (dy < -0.2) {
                d.hoverMoves = Math.max(0, d.hoverMoves - 2);   // actually falling
            }
        }
    }

    private boolean movementExempt(Player p) {
        GameMode gm = p.getGameMode();
        if (gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR) return true;
        if (p.getAllowFlight() || p.isFlying() || p.isGliding() || p.isInsideVehicle() || p.isRiptiding()
                || p.isSwimming() || p.isDead()) return true;
        if (p.hasPotionEffect(PotionEffectType.LEVITATION) || p.hasPotionEffect(PotionEffectType.SLOW_FALLING)
                || p.hasPotionEffect(PotionEffectType.DOLPHINS_GRACE)) return true;
        return p.hasPermission("bedrockguard.bypass");
    }

    /** Any collidable block under or right around the player's feet. */
    private static boolean nearSolid(Location l) {
        BoundingBox box = new BoundingBox(l.getX() - 0.5, l.getY() - 0.7, l.getZ() - 0.5,
                l.getX() + 0.5, l.getY() + 0.2, l.getZ() + 0.5);
        for (int x = (int) Math.floor(box.getMinX()); x <= (int) Math.floor(box.getMaxX()); x++)
            for (int y = (int) Math.floor(box.getMinY()); y <= (int) Math.floor(box.getMaxY()); y++)
                for (int z = (int) Math.floor(box.getMinZ()); z <= (int) Math.floor(box.getMaxZ()); z++) {
                    Block b = l.getWorld().getBlockAt(x, y, z);
                    if (b.getType().isSolid() || !b.isPassable()) return true;
                }
        return false;
    }

    private static boolean nearClimbOrFluid(Location l) {
        for (int x = -1; x <= 1; x++)
            for (int y = -1; y <= 2; y++)
                for (int z = -1; z <= 1; z++) {
                    Block b = l.clone().add(x * 0.6, y, z * 0.6).getBlock();
                    Material m = b.getType();
                    if (b.isLiquid() || Tag.CLIMBABLE.isTagged(m) || m == Material.COBWEB || m == Material.POWDER_SNOW
                            || m == Material.SCAFFOLDING || m == Material.BUBBLE_COLUMN || m == Material.SLIME_BLOCK
                            || m == Material.HONEY_BLOCK || m == Material.SWEET_BERRY_BUSH || m == Material.KELP
                            || m == Material.KELP_PLANT || m == Material.SEAGRASS || m == Material.TALL_SEAGRASS) return true;
                }
        return false;
    }

    private static boolean touches(Location l, Tag<Material> tag) {
        return tag.isTagged(l.clone().add(0, -0.5, 0).getBlock().getType())
                || tag.isTagged(l.clone().add(0, -1.0, 0).getBlock().getType());
    }

    private void setback(Player p, Data d) {
        Location back = d.lastGood;
        if (back == null || back.getWorld() != p.getWorld()) return;
        Location dest = back.clone();
        dest.setYaw(p.getLocation().getYaw());
        dest.setPitch(p.getLocation().getPitch());
        p.teleportAsync(dest);
        d.resetMovement();
    }

    // ------------------------------------------------------------------ combat checks

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p) || e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        Data d = data.get(p.getUniqueId());
        if (d == null || p.hasPermission("bedrockguard.bypass") || p.getGameMode() == GameMode.CREATIVE) return;
        long now = System.currentTimeMillis();

        if (cpsOn) {
            d.hits.addLast(now);
            while (!d.hits.isEmpty() && now - d.hits.peekFirst() > 1000) d.hits.pollFirst();
            if (d.hits.size() > maxCps) {
                flag(p, d, "AutoClicker", d.hits.size() + "/" + maxCps + " cps", vlCps);
                if (cpsCancel) { e.setCancelled(true); return; }
            }
        }

        if (reachOn && now >= d.graceUntil) {
            double reach = distanceToBox(p.getEyeLocation().toVector(), e.getEntity());
            if (reach > maxReach) {
                flag(p, d, "Reach", String.format(Locale.ROOT, "%.2f/%.2f blocks", reach, maxReach), vlReach);
                if (reachCancel) e.setCancelled(true);
            }
        }
    }

    private static double distanceToBox(Vector eye, Entity target) {
        BoundingBox b = target.getBoundingBox();
        double x = Math.max(b.getMinX(), Math.min(eye.getX(), b.getMaxX()));
        double y = Math.max(b.getMinY(), Math.min(eye.getY(), b.getMaxY()));
        double z = Math.max(b.getMinZ(), Math.min(eye.getZ(), b.getMaxZ()));
        return eye.distance(new Vector(x, y, z));
    }

    // ------------------------------------------------------------------ alerts

    private void flag(Player p, Data d, String check, String info, double add) {
        d.vl += add;
        String vl = String.format(Locale.ROOT, "%.1f", d.vl);
        String raw = alertFormat.replace("{player}", p.getName()).replace("{check}", check)
                .replace("{info}", info).replace("{vl}", vl);
        Component msg;
        try { msg = mm.deserialize(raw); } catch (Exception ex) { msg = Component.text(raw); }
        getLogger().info(p.getName() + " failed " + check + " (" + info + ") [VL " + vl + "]");
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("bedrockguard.alerts")) staff.sendMessage(msg);
        }
        if (punishOn && d.vl >= punishAt && !d.punished) {
            d.punished = true;
            String cmd = punishCmd.replace("{player}", p.getName());
            Bukkit.getGlobalRegionScheduler().execute(this, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
        }
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "list";
        switch (sub) {
            case "reload" -> {
                loadSettings();
                sender.sendMessage("§aBedrockGuard reloaded.");
            }
            case "check" -> {
                if (args.length < 2) { sender.sendMessage("§e/" + label + " check <player>"); return true; }
                Player t = Bukkit.getPlayerExact(args[1]);
                if (t == null) { sender.sendMessage("§cPlayer not online."); return true; }
                Data d = data.get(t.getUniqueId());
                sender.sendMessage("§b" + t.getName() + "§7: " + (isBedrock(t) ? "§aBedrock" : "§fJava")
                        + "§7, GuardAC bypass: " + (t.hasPermission("guardac.bypass") ? "§ayes" : "§cno")
                        + (d != null ? String.format(Locale.ROOT, "§7, VL §e%.1f", d.vl) : ""));
            }
            default -> {
                List<String> names = new ArrayList<>();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    Data d = data.get(p.getUniqueId());
                    if (d != null) names.add(p.getName() + String.format(Locale.ROOT, " (VL %.1f)", d.vl));
                }
                sender.sendMessage("§bBedrock players online (" + names.size() + "): §f" + (names.isEmpty() ? "none" : String.join(", ", names)));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) return List.of("list", "check", "reload");
        if (args.length == 2 && args[0].equalsIgnoreCase("check")) {
            List<String> out = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) out.add(p.getName());
            return out;
        }
        return List.of();
    }

    // ------------------------------------------------------------------ per-player state

    private static final class Data {
        volatile double vl;
        boolean punished;
        long graceUntil, lastIce;
        Location lastGood;
        long windowStart = System.currentTimeMillis();
        double windowDist;
        boolean windowExempt;
        int fastWindows, hoverMoves;
        final ArrayDeque<Long> hits = new ArrayDeque<>();

        void grace(long ms) { graceUntil = Math.max(graceUntil, System.currentTimeMillis() + ms); }

        void resetMovement() {
            windowStart = System.currentTimeMillis();
            windowDist = 0;
            windowExempt = true;
            fastWindows = 0;
            hoverMoves = 0;
        }
    }
}
