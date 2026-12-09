package com.rexo.bedwars.optimizer;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.atomic.AtomicLong;

import com.rexo.bedwars.clienthelper.ClientOffloadManager;

/**
 * BedWarsOptimizer — CPU profiler + dynamic client-side load offload + health display.
 *
 * Java clients with the mod:
 *   - Receive offloaded work based on CPU capability
 *   - Render health as a number + hearts over players (Hypixel BedWars style)
 *     Health calculation is done by the client of the player whose health is displayed
 *   - MUST have mod v1.1.1 or higher, otherwise kicked after grace period
 *   - Version detection (v1.1.1): client sends a per-version hash; mismatched
 *     hash = wrong mod version = kicked immediately
 * Bedrock clients: handled server-side (no mod required, no kicking)
 *   - Geyser/Floodgate processing may be offloaded to capable Java clients
 *
 * Work is dynamically split using: server TPS, RAM usage, number of capable clients
 */
public class BedWarsOptimizer extends JavaPlugin {

    private static BedWarsOptimizer instance;
    private ProfilerConfig config;
    private Profiler profiler;
    private LoadReportManager reportManager;
    private ClientComm clientComm;
    private ModEnforcer modEnforcer;
    private HealthDisplayManager healthDisplayManager;
    private final AtomicLong totalEntities = new AtomicLong(0);
    private final AtomicLong hotEntities = new AtomicLong(0);
    private final AtomicLong hotTiles = new AtomicLong(0);

    @Override
    public void onEnable() {
        instance = this;
        saveDefaultConfig();
        config = new ProfilerConfig(getConfig());

        profiler = new Profiler(this, config);
        reportManager = new LoadReportManager(this, config);
        clientComm = new ClientComm(this, config, reportManager);
        modEnforcer = new ModEnforcer(this, config);
        healthDisplayManager = new HealthDisplayManager(this, config);

        profiler.enable();
        reportManager.enable();
        clientComm.enable();
        modEnforcer.enable();
        healthDisplayManager.enable();

        // Register plugin channels: outgoing so we can send packets to clients,
        // incoming so the server receives the client's registration handshake
        // (ModEnforcer is a PluginMessageListener).
        try {
            getServer().getMessenger().registerOutgoingPluginChannel(this, ModEnforcer.REGISTER_CHANNEL);
            getServer().getMessenger().registerOutgoingPluginChannel(this, ClientOffloadManager.HEALTH_DISPLAY_CHANNEL);
            getServer().getMessenger().registerIncomingPluginChannel(this, ModEnforcer.REGISTER_CHANNEL, modEnforcer);
        } catch (Exception e) {
            getLogger().warning("Could not register plugin channels: " + e.getMessage());
        }

        // Register event listeners (mod registration, not enforcement)
        getServer().getPluginManager().registerEvents(modEnforcer, this);

        getLogger().info("BedWarsOptimizer v1.1.1 enabled — profiling: " + config.getProfileMode()
                + " | offload: " + config.isOffloadEnabled()
                + " | health-display: " + config.isHealthDisplayEnabled()
                + " | kick-no-mod: true (version hash enforced)");

        // Register command
        getCommand("bwopt").setExecutor(new OptimizerCommand(this));
    }

    @Override
    public void onDisable() {
        if (profiler != null) profiler.disable();
        if (reportManager != null) reportManager.disable();
        if (clientComm != null) clientComm.disable();
        if (modEnforcer != null) modEnforcer.disable();
        if (healthDisplayManager != null) healthDisplayManager.disable();
        instance = null;
        getLogger().info("BedWarsOptimizer disabled.");
    }

    public static BedWarsOptimizer getInstance() { return instance; }
    public ProfilerConfig getProfilerConfig() { return config; }
    public Profiler getProfiler() { return profiler; }
    public LoadReportManager getReportManager() { return reportManager; }
    public ClientComm getClientComm() { return clientComm; }
    public ModEnforcer getModEnforcer() { return modEnforcer; }
    public HealthDisplayManager getHealthDisplayManager() { return healthDisplayManager; }
    public long getTotalEntities() { return totalEntities.get(); }
    public long getHotEntities() { return hotEntities.get(); }
    public long getHotTiles() { return hotTiles.get(); }

    public void recordEntity(long n) { totalEntities.addAndGet(n); }
    public void recordHotEntity(long n) { hotEntities.addAndGet(n); }
    public void recordHotTile(long n) { hotTiles.addAndGet(n); }

    public void resetCounters() {
        totalEntities.set(0);
        hotEntities.set(0);
        hotTiles.set(0);
    }
}