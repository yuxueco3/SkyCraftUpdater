package org.skycraft.updater.core;

import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** Shared-key authentication for updater HTTP requests. */
public final class UpdateAuth {
	public static final String HEADER = "X-SkyCraft-Updater-Key";

	private UpdateAuth() {
	}

	public static String normalize(String key) {
		return key == null ? "" : key.trim();
	}

	// Keep existing ASCII installations wire-compatible. Escape the prefix too so two
	// different configured keys cannot produce the same HTTP header.
	private static String wireKey(String key) {
		if (!key.startsWith("scu-utf8:") && key.chars().allMatch(c -> c >= 32 && c <= 126)) {
			return key;
		}
		return "scu-utf8:" + Base64.getEncoder().encodeToString(key.getBytes(StandardCharsets.UTF_8));
	}

	public static void apply(HttpURLConnection connection, String key) {
		if (key != null && !key.isEmpty()) {
			connection.setRequestProperty(HEADER, wireKey(key));
		}
	}

	public static boolean matches(String expected, String provided) {
		if (expected == null || expected.isEmpty()) {
			return true;
		}
		if (provided == null) {
			return false;
		}
		return MessageDigest.isEqual(
			wireKey(expected).getBytes(StandardCharsets.UTF_8),
			provided.getBytes(StandardCharsets.UTF_8)
		);
	}
}
