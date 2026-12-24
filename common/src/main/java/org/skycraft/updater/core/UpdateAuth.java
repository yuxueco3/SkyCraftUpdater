package org.skycraft.updater.core;

import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Shared-key authentication for updater HTTP requests. */
public final class UpdateAuth {
	public static final String HEADER = "X-SkyCraft-Updater-Key";

	private UpdateAuth() {
	}

	public static String normalize(String key) {
		return key == null ? "" : key.trim();
	}

	public static void apply(HttpURLConnection connection, String key) {
		if (key != null && !key.isEmpty()) {
			connection.setRequestProperty(HEADER, key);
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
			expected.getBytes(StandardCharsets.UTF_8),
			provided.getBytes(StandardCharsets.UTF_8)
		);
	}
}
