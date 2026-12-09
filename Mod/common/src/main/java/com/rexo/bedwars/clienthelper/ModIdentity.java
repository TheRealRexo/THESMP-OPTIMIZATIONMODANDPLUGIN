package com.rexo.bedwars.clienthelper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Mod identity — version + per-version hash (v1.1.1).
 *
 * Every mod release derives a deterministic hash from its version string:
 * <pre>
 *   hash = SHA-256("bedwars-optimizer::<version>")   (lowercase hex)
 * </pre>
 * The client mod sends this hash to the server with its registration
 * handshake. The server plugin computes the expected hash for the version
 * it requires and rejects (kicks) any client whose hash does not match —
 * this is how the plugin reliably detects the correct mod version instead
 * of trusting a self-reported version string.
 *
 * When cutting a new mod version, update MOD_VERSION; the hash follows
 * automatically and the plugin must accept the new hash.
 */
public final class ModIdentity {

    /** Mod identifier, part of the hash input (shared with the server plugin). */
    public static final String MOD_ID = "bedwars-optimizer";

    /** Current mod version. */
    public static final String MOD_VERSION = "1.1.1";

    /** Hash of the current version — sent to the server with the registration handshake. */
    public static final String MOD_HASH = computeHash(MOD_VERSION);

    private ModIdentity() {
    }

    /**
     * Compute the version hash: SHA-256 of "bedwars-optimizer::<version>",
     * lowercase hex. Must stay in sync with the server plugin's formula.
     *
     * @param version the mod version (e.g. "1.1.1")
     * @return 64-char lowercase hex string
     */
    public static String computeHash(String version) {
        String input = MOD_ID + "::" + version;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xFF));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable — cannot compute mod hash", e);
        }
    }

    /** Short form for log output (first 12 chars + ellipsis). */
    public static String abbreviate(String hash) {
        if (hash == null) return "null";
        return hash.length() > 12 ? hash.substring(0, 12) + "…" : hash;
    }
}
