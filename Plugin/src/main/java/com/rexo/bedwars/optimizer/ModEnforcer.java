package com.rexo.bedwars.optimizer;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerPluginMessageEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRegisterChannelEvent;
import org.bukkit.scheduler.BukkitTask;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * ModEnforcer — manages client mod registration and dynamic load offload.
 *
 * Features (v1.1.1):
 *   - Java clients with mod v1.1.1: receive health display + offload tasks
 *   - Java clients WITHOUT the mod: kicked after grace period
 *   - Java clients with a WRONG mod version: the client presents a
 *     per-version hash in its handshake; a hash that does not match the
 *     expected version is rejected and the player is kicked immediately
 *   - Bedrock clients: handled server-side, may receive offloaded Geyser processing
 *
 * Dynamically splits workload based on:
 *   - Server TPS / load
 *   - Number of capable clients
 */
public class ModEnforcer implements Listener {

    /** Plugin channel the client mod sends its registration handshake on. */
    public static final String REGISTER_CHANNEL = "bedwars:register";

    private static final int KICK_GRACE_SECONDS = 5;

    private final BedWarsOptimizer plugin;
    private final ProfilerConfig config;
    private final Map<UUID, ClientInfo> registeredClients = new ConcurrentHashMap<>();
    /** Players whose handshake presented a wrong/missing version hash. */
    private final Map<UUID, String> rejectedClients = new ConcurrentHashMap<>();
    private final Map<UUID, Long> joinTime = new ConcurrentHashMap<>();
    private boolean floodgateAvailable = false;
    private BukkitTask kickTask;
    private final AtomicInteger geyserOffloadCount = new AtomicInteger(0);

    public ModEnforcer(BedWarsOptimizer plugin, ProfilerConfig config) {
        this.plugin = plugin;
        this.config = config;
        // Probe for Floodgate API on startup
        try {
            Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            floodgateAvailable = true;
            plugin.getLogger().info("Floodgate API detected — Bedrock detection active");
        } catch (ClassNotFoundException e) {
            plugin.getLogger().warning("Floodgate API not found — Geyser players will be treated as Java");
        }
        plugin.getLogger().info("Version detection active — expected mod v"
                + ModIdentity.EXPECTED_MOD_VERSION + " (hash: "
                + ModIdentity.abbreviate(ModIdentity.EXPECTED_MOD_HASH) + ")");
    }

    public void enable() {
        if (kickTask != null) return;
        kickTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::checkKicks, 0, 20L * KICK_GRACE_SECONDS);
    }

    public void disable() {
        if (kickTask != null) {
            kickTask.cancel();
            kickTask = null;
        }
    }

    // ─── Handshake (client mod → server) ────────────────────────────────────────

    /**
     * A Java client is asking to open a plugin channel.
     * Approve our registration channel so we receive its handshake.
     */
    @EventHandler
    public void onPlayerRegisterChannel(PlayerRegisterChannelEvent event) {
        if (REGISTER_CHANNEL.equalsIgnoreCase(event.getChannel())) {
            event.setWillRegister(true);
        }
    }

    /**
     * Receive a plugin message from a client.
     * Handles the registration handshake:
     * {@code type=register&v=2&client=<uuid>&cpu=<0.00>&threads=<n>&hash=<sha256-hex>}
     *
     * The hash is the per-version hash the client mod computed; it is
     * validated before the client is registered.
     */
    @EventHandler
    public void onPlayerPluginMessage(PlayerPluginMessageEvent event) {
        if (!REGISTER_CHANNEL.equalsIgnoreCase(event.getChannel())) return;
        Player player = event.getPlayer();

        String payload = new String(event.getMessage(), StandardCharsets.UTF_8);
        Map<String, String> params = parseKeyValues(payload);
        if (!"register".equals(params.get("type"))) return;

        double cpu = 0.5;
        String cpuParam = params.get("cpu");
        if (cpuParam != null) {
            try {
                cpu = Double.parseDouble(cpuParam);
            } catch (NumberFormatException ignored) {
                // fall back to default estimate
            }
        }

        registerClient(player.getUniqueId(), cpu, params.get("hash"));
    }

    /**
     * Parse a {@code key=value&key=value} plugin-channel payload.
     */
    private static Map<String, String> parseKeyValues(String payload) {
        Map<String, String> out = new HashMap<>();
        for (String part : payload.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return out;
    }

    // ─── Join / quit ───────────────────────────────────────────────────────────

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        joinTime.put(uuid, System.currentTimeMillis());
        rejectedClients.remove(uuid);

        if (isBedrock(uuid)) {
            plugin.getLogger().fine("Bedrock player joined: " + player.getName());
            // Bedrock players can still receive offloaded work
            return;
        }

        // Java player — check if they have the mod
        if (!registeredClients.containsKey(uuid)) {
            plugin.getLogger().warning("Java player without mod v" + ModIdentity.EXPECTED_MOD_VERSION + ": " + player.getName());
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        registeredClients.remove(uuid);
        rejectedClients.remove(uuid);
        joinTime.remove(uuid);
    }

    /**
     * Check if any Java players without the mod should be kicked.
     * Wrong-version clients are already kicked immediately on their
     * handshake; this sweep covers clients that never send one.
     */
    private void checkKicks() {
        long now = System.currentTimeMillis();

        for (Map.Entry<UUID, Long> entry : joinTime.entrySet()) {
            UUID uuid = entry.getKey();
            Player player = plugin.getServer().getPlayer(uuid);
            if (player == null || !player.isOnline()) continue;
            if (isBedrock(uuid)) continue;
            if (registeredClients.containsKey(uuid)) continue;

            long elapsed = (now - entry.getValue()) / 1000;
            if (elapsed < KICK_GRACE_SECONDS) continue;

            if (rejectedClients.containsKey(uuid)) {
                player.kickPlayer("§c[BedWarsOptimizer] §7Please update the BedWarsOptimizer mod to v"
                        + ModIdentity.EXPECTED_MOD_VERSION + " to play.");
                plugin.getLogger().info("Kicked " + player.getName() + " — wrong mod version (expected v"
                        + ModIdentity.EXPECTED_MOD_VERSION + ")");
            } else {
                player.kickPlayer("§c[BedWarsOptimizer] §7You must install mod v"
                        + ModIdentity.EXPECTED_MOD_VERSION + " to play.");
                plugin.getLogger().info("Kicked " + player.getName() + " — no mod v" + ModIdentity.EXPECTED_MOD_VERSION);
            }
        }
    }

    // ─── Registration (validated) ──────────────────────────────────────────────

    /**
     * Called when a Java client mod sends its handshake packet.
     *
     * v1.1.1 — version detection by hash: the client presents a per-version
     * hash (SHA-256 of "bedwars-optimizer::<version>"). It is validated
     * against {@link ModIdentity#EXPECTED_MOD_HASH}:
     * <ul>
     *   <li>match → client is registered and receives offload + health display</li>
     *   <li>mismatch → client is on the wrong mod version: marked rejected
     *       and kicked immediately ("update the mod" message) — not let in</li>
     * </ul>
     *
     * @param playerId      the connecting player
     * @param cpuCapability CPU capability self-reported by the client
     * @param versionHash   hash presented by the client (null/absent on old builds)
     */
    public void registerClient(UUID playerId, double cpuCapability, String versionHash) {
        if (!ModIdentity.isValidHash(versionHash)) {
            Player p = plugin.getServer().getPlayer(playerId);
            String name = p != null ? p.getName() : playerId.toString();
            plugin.getLogger().warning("Rejected mod registration from " + name
                    + " — version hash " + ModIdentity.abbreviate(versionHash)
                    + " != expected " + ModIdentity.abbreviate(ModIdentity.EXPECTED_MOD_HASH)
                    + " (v" + ModIdentity.EXPECTED_MOD_VERSION + ")");
            rejectedClients.put(playerId, versionHash);

            if (p != null) {
                p.kickPlayer("§c[BedWarsOptimizer] §7Please update the BedWarsOptimizer mod to v"
                        + ModIdentity.EXPECTED_MOD_VERSION + " and rejoin.");
            }
            return;
        }

        rejectedClients.remove(playerId);
        registeredClients.put(playerId, new ClientInfo(playerId, cpuCapability));
        joinTime.remove(playerId);
        plugin.getLogger().info("Client mod registered: " + playerId
                + " (v" + ModIdentity.EXPECTED_MOD_VERSION
                + ", cpu: " + String.format(Locale.ROOT, "%.2f", cpuCapability)
                + ", hash: " + ModIdentity.abbreviate(ModIdentity.EXPECTED_MOD_HASH) + ")");

        Player p = plugin.getServer().getPlayer(playerId);
        if (p != null) {
            p.sendMessage("§a§lBedWarsOptimizer §7— mod v" + ModIdentity.EXPECTED_MOD_VERSION
                    + " detected! Load optimization active.");
        }
    }

    /**
     * Get number of registered (mod-equipped) Java clients.
     */
    public int getRegisteredCount() {
        return registeredClients.size();
    }

    /**
     * Get number of players rejected for a wrong mod version.
     */
    public int getRejectedCount() {
        return rejectedClients.size();
    }

    /**
     * Get number of known Bedrock players on the server.
     */
    public int getBedrockPlayerCount() {
        return (int) Bukkit.getOnlinePlayers().stream()
                .filter(p -> isBedrock(p.getUniqueId()))
                .count();
    }

    /**
     * Estimate CPU capability for a Java client based on hardware (ping excluded in v1.1).
     */
    public double estimateClientCpu(Player player) {
        if (player == null) return 0.5;
        int cores = Runtime.getRuntime().availableProcessors();
        if (cores >= 16) return 1.0;
        if (cores >= 8) return 0.9;
        if (cores >= 6) return 0.7;
        if (cores >= 4) return 0.5;
        return 0.3;
    }

    /**
     * Calculate server load factor (0.0 = idle, 1.0 = max load).
     * Based on TPS deficit and RAM usage.
     */
    public double getServerLoadFactor() {
        double[] tps = Bukkit.getTPS();
        double currentTps = Math.min(tps[0], 20.0);
        double tpsLoad = Math.max(0.0, (20.0 - currentTps) / 20.0);

        long totalMem = Runtime.getRuntime().totalMemory();
        long maxMem = Runtime.getRuntime().maxMemory();
        double ramLoad = (double) (totalMem - Runtime.getRuntime().freeMemory()) / maxMem;

        // Weighted combination: TPS matters more
        return Math.min(1.0, tpsLoad * 0.7 + ramLoad * 0.3);
    }

    /**
     * Check if the server has high load and needs to offload Geyser processing.
     */
    public boolean needsGeyserOffload() {
        return getServerLoadFactor() > 0.7 && getBedrockPlayerCount() > 0;
    }

    /**
     * Get the number of Geyser offload tasks completed.
     */
    public int getGeyserOffloadCount() {
        return geyserOffloadCount.get();
    }

    /**
     * Increment Geyser offload counter.
     */
    public void incrementGeyserOffload() {
        geyserOffloadCount.incrementAndGet();
    }

    /**
     * Get the list of registered Java clients with their estimated capabilities.
     */
    public Map<UUID, ClientInfo> getRegisteredClients() {
        return registeredClients;
    }

    // ─── Bedrock detection ───────────────────────────────────────────────────────

    /**
     * Check if a player is a Bedrock (Geyser/Floodgate) player.
     * Returns false if Floodgate is not present (conservative: treat as Java).
     */
    public boolean isBedrock(UUID uuid) {
        return isBedrockPlayer(uuid);
    }

    private boolean isBedrockPlayer(UUID uuid) {
        if (!floodgateAvailable) return false;
        try {
            Object api = Class.forName("org.geysermc.floodgate.api.FloodgateApi")
                    .getMethod("getInstance")
                    .invoke(null);
            return (boolean) api.getClass().getMethod("isFloodgatePlayer", UUID.class)
                    .invoke(api, uuid);
        } catch (Exception e) {
            return false;
        }
    }

    // ─── Inner class ─────────────────────────────────────────────────────────────

    public static class ClientInfo {
        final UUID playerId;
        final double cpuCapability; // 0.0-1.0
        long lastReportTime;

        ClientInfo(UUID playerId, double cpuCapability) {
            this.playerId = playerId;
            this.cpuCapability = cpuCapability;
            this.lastReportTime = System.currentTimeMillis();
        }

        public UUID getPlayerId() { return playerId; }
        public double getCpuCapability() { return cpuCapability; }
    }
}
