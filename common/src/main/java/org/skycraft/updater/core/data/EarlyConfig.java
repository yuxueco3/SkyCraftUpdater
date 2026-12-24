package org.skycraft.updater.core.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 在 Forge 的配置系统可用之前解析配置，供 RFB 插件 / coremod 这类 bootstrap 钩子使用。
 *
 * <p>支持两种格式：1.7.10 与 1.12.2 的 Forge {@code .cfg}（{@code B:key=value}、
 * {@code S:ignores < ... >} 多行列表），以及 1.16.5 的 TOML（{@code [general]} + {@code key = value}）。
 * 只认我们自己写的那几个键，其它内容一律忽略。</p>
 */
public final class EarlyConfig {
	public final boolean enableUpdate;
	public final String serverIp;
	public final int serverPort;
	public final String authKey;
	public final boolean useHttps;
	public final List<String> ignores;

	private EarlyConfig(boolean enableUpdate, String serverIp, int serverPort, String authKey, boolean useHttps, List<String> ignores) {
		this.enableUpdate = enableUpdate;
		this.serverIp = serverIp;
		this.serverPort = serverPort;
		this.authKey = authKey;
		this.useHttps = useHttps;
		this.ignores = ignores;
	}

	/** 配置不存在或没有 {@code serverIp} 时返回 {@code null}，交给 Forge 侧的流程处理。 */
	public static EarlyConfig load(Path configDir, String fileName) throws IOException {
		Path file = configDir.resolve("SkyCraftUpdater").resolve(fileName);
		if (!Files.isRegularFile(file)) {
			return null;
		}
		return fileName.endsWith(".toml") ? parseToml(file) : parseCfg(file);
	}

	private static EarlyConfig parseCfg(Path file) throws IOException {
		boolean enableUpdate = true;
		String serverIp = null;
		int serverPort = 80;
		String authKey = "";
		boolean useHttps = false;
		List<String> ignores = new ArrayList<>();

		String section = "";
		List<String> list = null;
		for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			if (list != null) {
				if (line.equals(">")) {
					list = null;
				} else {
					list.add(line);
				}
				continue;
			}
			if (line.endsWith("{")) {
				section = line.substring(0, line.length() - 1).trim();
				continue;
			}
			if (line.equals("}")) {
				section = "";
				continue;
			}
			if (!section.equals("general")) {
				continue;
			}
			int equals = line.indexOf('=');
			if (equals < 0) {
				// "S:ignores <" 这种没有等号，列表值从下一行开始
				if (line.endsWith("<")) {
					list = new ArrayList<>();
					ignores = list;
				}
				continue;
			}
			String key = line.substring(0, equals).trim();
			int colon = key.indexOf(':');
			if (colon >= 0) {
				key = key.substring(colon + 1);
			}
			String value = line.substring(equals + 1).trim();
			if ("enableUpdate".equals(key)) {
				enableUpdate = Boolean.parseBoolean(value);
			} else if ("serverIp".equals(key)) {
				serverIp = value.isEmpty() ? null : value;
			} else if ("serverPort".equals(key)) {
				serverPort = parseInt(value, serverPort);
			} else if ("authKey".equals(key)) {
				authKey = value;
			} else if ("useHttps".equals(key)) {
				useHttps = Boolean.parseBoolean(value);
			}
		}
		if (serverIp == null) {
			return null;
		}
		return new EarlyConfig(enableUpdate, serverIp, serverPort, authKey, useHttps, freeze(ignores));
	}

	private static EarlyConfig parseToml(Path file) throws IOException {
		boolean enableUpdate = true;
		String serverIp = null;
		int serverPort = 80;
		String authKey = "";
		boolean useHttps = false;
		List<String> ignores = new ArrayList<>();

		String section = "";
		for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			if (line.startsWith("[") && line.endsWith("]")) {
				String name = line.substring(1, line.length() - 1).trim();
				int dot = name.indexOf('.');
				section = (dot < 0 ? name : name.substring(0, dot)).replace("\"", "").trim();
				continue;
			}
			if (!section.equals("general")) {
				continue;
			}
			int equals = line.indexOf('=');
			if (equals < 0) {
				continue;
			}
			String key = line.substring(0, equals).trim();
			String value = line.substring(equals + 1).trim();
			if ("enableUpdate".equals(key)) {
				enableUpdate = "true".equals(value);
			} else if ("serverIp".equals(key)) {
				String parsed = unquote(value);
				serverIp = parsed == null || parsed.isEmpty() ? null : parsed;
			} else if ("serverPort".equals(key)) {
				serverPort = parseInt(value, serverPort);
			} else if ("authKey".equals(key)) {
				String parsed = unquote(value);
				authKey = parsed == null ? "" : parsed;
			} else if ("useHttps".equals(key)) {
				useHttps = "true".equalsIgnoreCase(value);
			} else if ("ignores".equals(key)) {
				ignores = parseTomlArray(value);
			}
		}
		if (serverIp == null) {
			return null;
		}
		return new EarlyConfig(enableUpdate, serverIp, serverPort, authKey, useHttps, freeze(ignores));
	}

	private static List<String> parseTomlArray(String value) {
		List<String> out = new ArrayList<>();
		int open = value.indexOf('[');
		int close = value.lastIndexOf(']');
		if (open < 0 || close <= open) {
			return out;
		}
		String inner = value.substring(open + 1, close);
		int i = 0;
		while (i < inner.length()) {
			int quote = inner.indexOf('"', i);
			if (quote < 0) {
				break;
			}
			int end = inner.indexOf('"', quote + 1);
			if (end < 0) {
				break;
			}
			out.add(inner.substring(quote + 1, end));
			i = end + 1;
		}
		return out;
	}

	private static String unquote(String value) {
		if (value.length() < 2) {
			return value;
		}
		char first = value.charAt(0);
		if (first == '"' || first == '\'') {
			int end = value.indexOf(first, 1);
			return end < 0 ? value.substring(1) : value.substring(1, end);
		}
		return value;
	}

	private static int parseInt(String value, int fallback) {
		String text = value.trim();
		if (text.endsWith("L") || text.endsWith("l")) {
			text = text.substring(0, text.length() - 1);
		}
		try {
			return Integer.parseInt(text);
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	private static List<String> freeze(List<String> values) {
		if (values.isEmpty()) {
			return Collections.emptyList();
		}
		return Collections.unmodifiableList(new ArrayList<>(values));
	}
}
