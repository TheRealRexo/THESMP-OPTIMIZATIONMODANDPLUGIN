package com.rexo.bedwars.clienthelper;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Client-side CPU offload manager + health display integration.
 *
 * Handles distributing work to strong clients based on their capabilities.
 * Also handles health display packets from the server — each client
 * renders health for its OWN player (not other players' clients).
 */
/**
 * Client-side CPU offload manager + health display integration.
 *
 * Handles distributing work to strong clients based on their capabilities.
 * Also handles health display packets from the server — each client
 * renders health for its OWN player (not other players' clients).
 */
public class ClientOffloadManager {
    private static final ClientOffloadManager instance = new ClientOffloadManager();

    /**
     * Initialize the offload manager.
     * Sets up the executor service and registers default state.
     */
    public static void init() {
        // Initialized lazily on first access; no-op if already initialized
    }

    public static ClientOffloadManager getInstance() {
        return instance;
    }

    /**
     * Plugin channel the registration handshake is sent on.
     *
     * The payload (see {@link #getRegistrationPayload()}) is key=value pairs
     * containing a per-version hash — the server plugin validates the hash
     * to detect the exact mod version and refuses entry if it is wrong.
     */
    public static final String REGISTRATION_CHANNEL = "bedwars:register";
    public static final String HEALTH_DISPLAY_CHANNEL = "bedwars:health_display";

    private final Map<String, ClientCapability> connectedClients = new ConcurrentHashMap<>();
    private final ExecutorService executor;
    private volatile boolean enabled;
    private volatile int taskIdCounter;
    private volatile boolean registeredWithServer = false;
    
    // Two-phase handshake fields
    private volatile String claimPayload;
    private volatile String clientId;
    private volatile double cpuCapability;
    private volatile int maxThreads;

    private final HealthDisplayManager healthManager = HealthDisplayManager.getInstance();
    private final AtomicInteger taskCount = new AtomicInteger(0);
    private final AtomicLong lastTaskTime = new AtomicLong(0);

    private ClientOffloadManager() {
        int cores = Runtime.getRuntime().availableProcessors();
        this.executor = Executors.newFixedThreadPool(Math.max(2, cores / 2));
        this.enabled = true;
        this.taskIdCounter = 0;
    }

    /**
     * Register this client with the server (Phase 1: Claim).
     * Sends a claim handshake so the server knows the mod is installed,
     * including a per-version hash so the server can verify the exact
     * mod version (v1.1.1: two-phase handshake with challenge/response).
     *
     * The serialized payload is available via {@link #getClaimPayload()}
     * — the loader helper should send it over {@link #REGISTRATION_CHANNEL}
     * using its own plugin channel API (Fabric/Forge/NeoForge/Quilt).
     */
    public void registerWithServer() {
        if (registeredWithServer) return;
        registeredWithServer = true;

        double cpuCapability = estimateCpuCapability();
        int maxThreads = Runtime.getRuntime().availableProcessors();

        // Generate client ID for this session
        this.clientId = UUID.randomUUID().toString();
        this.cpuCapability = cpuCapability;
        this.maxThreads = maxThreads;

        // Generate claim payload (type=claim, not type=register)
        claimPayload = serializeClaim(clientId, cpuCapability, maxThreads, ModIdentity.MOD_HASH);

        System.out.println("[BWOpt] Registering with server (claim) — cpu: " + cpuCapability
                + ", threads: " + maxThreads
                + ", mod: " + ModIdentity.MOD_VERSION
                + ", hash: " + ModIdentity.abbreviate(ModIdentity.MOD_HASH));
    }

    /**
     * Get the serialized claim payload to send over the plugin channel
     * {@link #REGISTRATION_CHANNEL} as UTF-8 bytes.
     * This is the Phase 1 payload: type=claim
     *
     * @return the key=value payload string, or null if not registered yet
     */
    public String getClaimPayload() {
        return claimPayload;
    }

    /**
     * Generate the version response payload (Phase 3) for a given challenge.
     * Payload: type=version_response&v=2&client=<uuid>&challenge=<token>&hash=<sha256>
     *
     * @param challenge the challenge token received from the server
     * @return the key=value payload string
     */
    public String getVersionResponsePayload(String challenge) {
        if (clientId == null) {
            // Fallback if not registered yet
            registerWithServer();
        }
        return serializeVersionResponse(clientId, challenge, ModIdentity.MOD_HASH);
    }

    /**
     * Call when the player disconnects from the server so the next join
     * re-sends the registration handshake with a fresh client id.
     */
    public void resetRegistration() {
        registeredWithServer = false;
        claimPayload = null;
        clientId = null;
        cpuCapability = 0.0;
        maxThreads = 0;
    }

    /**
     * Serialize a claim packet into the plugin-channel payload:
     * {@code type=claim&v=2&client=<uuid>&cpu=<0.00>&threads=<n>&hash=<sha256-hex>}
     */
    private String serializeClaim(String clientId, double cpuCapability, int maxThreads, String versionHash) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("type=claim&v=2");
        sb.append("&client=").append(clientId);
        sb.append("&cpu=").append(String.format(java.util.Locale.ROOT, "%.2f", cpuCapability));
        sb.append("&threads=").append(maxThreads);
        sb.append("&hash=").append(versionHash != null ? versionHash : "missing");
        return sb.toString();
    }

    /**
     * Serialize a version response packet:
     * {@code type=version_response&v=2&client=<uuid>&challenge=<token>&hash=<sha256-hex>}
     */
    private String serializeVersionResponse(String clientId, String challenge, String versionHash) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("type=version_response&v=2");
        sb.append("&client=").append(clientId);
        sb.append("&challenge=").append(challenge);
        sb.append("&hash=").append(versionHash != null ? versionHash : "missing");
        return sb.toString();
    }

    /**
     * Check if this client has registered with the server.
     */
    public boolean isRegisteredWithServer() {
        return registeredWithServer;
    }

    /**
     * Register a new client with its CPU capability.
     */
    public void registerClient(String clientId, double cpuCapability, int maxThreads) {
        connectedClients.put(clientId, new ClientCapability(clientId, cpuCapability, maxThreads));
        System.out.println("[BWOpt] Client registered: " + clientId + " (CPU: " + cpuCapability + ")");
    }

    /**
     * Unregister a client.
     */
    public void unregisterClient(String clientId) {
        connectedClients.remove(clientId);
    }

    /**
     * Submit an offload task to a strong client.
     */
    public Future<?> submitTask(String clientId, Runnable task) {
        ClientCapability client = connectedClients.get(clientId);
        if (client == null || !client.isStrongEnough()) {
            return null;
        }
        taskIdCounter++;
        return executor.submit(() -> {
            try {
                long start = System.nanoTime();
                task.run();
                long end = System.nanoTime();
                System.out.println("[BWOpt] Task " + taskIdCounter + " completed in " +
                    ((end - start) / 1_000_000) + "ms by client " + clientId);
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
    }

    /**
     * Get all strong clients.
     */
    public Map<String, ClientCapability> getStrongClients() {
        Map<String, ClientCapability> strong = new HashMap<>();
        for (var entry : connectedClients.entrySet()) {
            if (entry.getValue().isStrongEnough()) {
                strong.put(entry.getKey(), entry.getValue());
            }
        }
        return strong;
    }

    /**
     * Check if a specific client is strong enough.
     */
    public boolean isClientStrong(String clientId) {
        ClientCapability client = connectedClients.get(clientId);
        return client != null && client.isStrongEnough();
    }

    /**
     * Handle a HealthDisplayPacket received from the server.
     * The client of the player whose health is displayed does the rendering.
     */
    public void handleHealthDisplay(BWOptimizerData.HealthDisplayPacket packet) {
        healthManager.applyHealthDisplay(packet);
    }

    /**
     * Render health display for a player.
     * Called from the render loop — draws number + hearts above player.
     *
     * @param uuid the UUID of the player whose health to render
     * @return formatted string or null
     */
    public String renderHealthForPlayer(String uuid) {
        return healthManager.renderHealthDisplay(uuid);
    }

    public void enable() {
        enabled = true;
    }

    public void disable() {
        enabled = false;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getNextTaskId() {
        return taskIdCounter++;
    }

    public HealthDisplayManager getHealthManager() {
        return healthManager;
    }

    private double estimateCpuCapability() {
        int cores = Runtime.getRuntime().availableProcessors();
        if (cores >= 16) return 1.0;
        if (cores >= 8) return 0.9;
        if (cores >= 6) return 0.7;
        if (cores >= 4) return 0.5;
        return 0.3;
    }

    // --- Inner classes ---

    public static class ClientCapability {
        private final String clientId;
        private final double cpuCapability;
        private final int maxThreads;

        public ClientCapability(String clientId, double cpuCapability, int maxThreads) {
            this.clientId = clientId;
            this.cpuCapability = cpuCapability;
            this.maxThreads = maxThreads;
        }

        public String getClientId() { return clientId; }
        public double getCpuCapability() { return cpuCapability; }
        public int getMaxThreads() { return maxThreads; }

        public boolean isStrongEnough() {
            return cpuCapability >= 0.6;
        }

        @Override
        public String toString() {
            return "ClientCapability{clientId='" + clientId + "', cpu=" + cpuCapability + "}";
        }
    }
}