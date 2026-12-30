package org.skycraft.updater.core.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 在 Forge 配置系统可用之前解析 {@code updater.cfg}（1.7.10/1.12.2）与
 * {@code updater-common.toml}（1.16.5）。只读取更新器自己的 {@code [general]} 键，
 * 遇到无法可靠解析的 TOML 语法时抛出 {@link IOException}，交由 Forge 侧读取。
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
		this.ignores = ignores.isEmpty() ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(ignores));
	}

	/** 配置不存在或没有 {@code serverIp} 时返回 {@code null}，交给 Forge 侧处理。 */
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
		boolean readingIgnores = false;
		for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
			String line = raw.trim();
			if (line.isEmpty() || line.startsWith("#")) {
				continue;
			}
			if (readingIgnores) {
				if (">".equals(line)) {
					readingIgnores = false;
				} else {
					ignores.add(line);
				}
				continue;
			}
			if (line.endsWith("{")) {
				section = line.substring(0, line.length() - 1).trim();
				continue;
			}
			if ("}".equals(line)) {
				section = "";
				continue;
			}
			if (!"general".equals(section)) {
				continue;
			}
			int equals = line.indexOf('=');
			if (equals < 0) {
				if (line.endsWith("<")) {
					readingIgnores = true;
					ignores = new ArrayList<>();
				}
				continue;
			}
			String key = line.substring(0, equals).trim();
			int colon = key.indexOf(':');
			if (colon >= 0) {
				key = key.substring(colon + 1);
			}
			String value = line.substring(equals + 1).trim();
			switch (key) {
				case "enableUpdate": enableUpdate = Boolean.parseBoolean(value); break;
				case "serverIp": serverIp = value.isEmpty() ? null : value; break;
				case "serverPort": serverPort = parseCfgInt(value, serverPort); break;
				case "authKey": authKey = value; break;
				case "useHttps": useHttps = Boolean.parseBoolean(value); break;
				default: break;
			}
		}
		return serverIp == null ? null : new EarlyConfig(enableUpdate, serverIp, serverPort, authKey, useHttps, ignores);
	}

	private static int parseCfgInt(String value, int fallback) {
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

	private static EarlyConfig parseToml(Path file) throws IOException {
		TomlReader reader = new TomlReader(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), file.toString());
		return reader.read();
	}

	private static final class TomlReader {
		private final String input;
		private final String source;
		private int pos;
		private boolean inGeneral;
		private boolean enableUpdate = true;
		private String serverIp;
		private int serverPort = 80;
		private String authKey = "";
		private boolean useHttps;
		private List<String> ignores = new ArrayList<>();

		private TomlReader(String input, String source) {
			this.input = input;
			this.source = source;
			if (!input.isEmpty() && input.charAt(0) == '\uFEFF') {
				pos = 1;
			}
		}

		private EarlyConfig read() throws IOException {
			while (true) {
				skipWsAndComments(true);
				if (pos >= input.length()) {
					return serverIp == null ? null : new EarlyConfig(enableUpdate, serverIp, serverPort, authKey, useHttps, ignores);
				}
				if (input.charAt(pos) == '[') {
					boolean arrayTable = input.startsWith("[[", pos);
					pos += arrayTable ? 2 : 1;
					String header = readKeyPath();
					skipWsAndComments(false);
					expect(']');
					if (arrayTable) {
						expect(']');
					}
					inGeneral = !arrayTable && "general".equals(header);
				} else {
					String key = readKeyPath();
					skipWsAndComments(false);
					expect('=');
					skipWsAndComments(false);
					if (!inGeneral) {
						skipValue();
					} else {
						switch (key) {
							case "enableUpdate": enableUpdate = readBoolean(); break;
							case "serverIp": String ip = readString(); serverIp = ip.isEmpty() ? null : ip; break;
							case "serverPort": serverPort = readInt(); break;
							case "authKey": authKey = readString(); break;
							case "useHttps": useHttps = readBoolean(); break;
							case "ignores": ignores = readStringArray(); break;
							default: skipValue(); break;
						}
					}
				}
				skipWsAndComments(false);
				if (pos < input.length() && input.charAt(pos) == '#') {
					skipLine();
				}
				if (pos < input.length()) {
					if (input.charAt(pos) == '\r') pos++;
					if (pos < input.length()) expect('\n');
				}
			}
		}

		private String readKeyPath() throws IOException {
			StringBuilder path = new StringBuilder();
			while (true) {
				skipWsAndComments(false);
				if (pos >= input.length()) {
					throw error("Expected key");
				}
				char c = input.charAt(pos);
				if (c == '"' || c == '\'') {
					path.append(readString());
				} else {
					int start = pos;
					while (pos < input.length() && isBareKey(input.charAt(pos))) pos++;
					if (pos == start) throw error("Invalid key");
					path.append(input, start, pos);
				}
				skipWsAndComments(false);
				if (pos < input.length() && input.charAt(pos) == '.') {
					path.append('.');
					pos++;
					continue;
				}
				return path.toString();
			}
		}

		private boolean readBoolean() throws IOException {
			String token = readToken();
			if ("true".equals(token)) return true;
			if ("false".equals(token)) return false;
			throw error("Invalid boolean: " + token);
		}

		private int readInt() throws IOException {
			String token = readToken().replace("_", "");
			try {
				return Integer.parseInt(token);
			} catch (NumberFormatException e) {
				throw error("Invalid integer: " + token);
			}
		}

		private String readToken() throws IOException {
			int start = pos;
			while (pos < input.length() && " \t\r\n#".indexOf(input.charAt(pos)) < 0) pos++;
			if (pos == start) throw error("Expected value");
			return input.substring(start, pos);
		}

		private String readString() throws IOException {
			if (input.startsWith("\"\"\"", pos) || input.startsWith("'''", pos)) {
				throw error("Multi-line strings are not supported");
			}
			char quote = pos < input.length() ? input.charAt(pos) : '\0';
			if (quote != '"' && quote != '\'') {
				throw error("Expected string");
			}
			pos++;
			StringBuilder out = new StringBuilder();
			while (pos < input.length()) {
				char c = input.charAt(pos++);
				if (c == quote) return out.toString();
				if (c == '\n' || c == '\r') throw error("Unterminated string");
				if (quote == '\'' || c != '\\') {
					out.append(c);
					continue;
				}
				if (pos >= input.length()) throw error("Unterminated escape");
				char esc = input.charAt(pos++);
				switch (esc) {
					case '"': out.append('"'); break;
					case '\\': out.append('\\'); break;
					case 'b': out.append('\b'); break;
					case 't': out.append('\t'); break;
					case 'n': out.append('\n'); break;
					case 'f': out.append('\f'); break;
					case 'r': out.append('\r'); break;
					case 'u': out.appendCodePoint(readUnicode(4)); break;
					case 'U': out.appendCodePoint(readUnicode(8)); break;
					default: throw error("Unsupported escape \\" + esc);
				}
			}
			throw error("Unterminated string");
		}

		private int readUnicode(int digits) throws IOException {
			if (pos + digits > input.length()) throw error("Incomplete unicode escape");
			String hex = input.substring(pos, pos + digits);
			pos += digits;
			try {
				int cp = Integer.parseInt(hex, 16);
				if (!Character.isValidCodePoint(cp) || (cp >= 0xD800 && cp <= 0xDFFF)) {
					throw error("Invalid unicode code point: " + hex);
				}
				return cp;
			} catch (NumberFormatException e) {
				throw error("Invalid unicode escape: " + hex);
			}
		}

		private List<String> readStringArray() throws IOException {
			List<String> values = new ArrayList<>();
			expect('[');
			while (true) {
				skipWsAndComments(true);
				if (pos >= input.length()) throw error("Unclosed array");
				if (input.charAt(pos) == ']') {
					pos++;
					return values;
				}
				values.add(readString());
				skipWsAndComments(true);
				if (pos < input.length() && input.charAt(pos) == ',') {
					pos++;
					continue;
				}
				expect(']');
				return values;
			}
		}

		private void skipValue() throws IOException {
			if (pos >= input.length()) throw error("Expected value");
			char c = input.charAt(pos);
			if (c == '[' || c == '{') {
				char close = c == '[' ? ']' : '}';
				int depth = 1;
				pos++;
				while (pos < input.length() && depth > 0) {
					char ch = input.charAt(pos);
					if (ch == '"' || ch == '\'') {
						readString();
					} else if (ch == '#') {
						skipLine();
					} else {
						if (ch == c) depth++;
						else if (ch == close) depth--;
						pos++;
					}
				}
				if (depth != 0) throw error("Unclosed " + c);
			} else if (c == '"' || c == '\'') {
				readString();
			} else {
				int start = pos;
				while (pos < input.length() && "\r\n#".indexOf(input.charAt(pos)) < 0) pos++;
				if (pos == start) throw error("Expected value");
			}
		}

		private void skipWsAndComments(boolean multiline) {
			while (pos < input.length()) {
				char c = input.charAt(pos);
				if (c == ' ' || c == '\t' || (multiline && (c == '\r' || c == '\n'))) {
					pos++;
				} else if (multiline && c == '#') {
					skipLine();
				} else {
					return;
				}
			}
		}

		private void skipLine() {
			while (pos < input.length() && input.charAt(pos) != '\n') pos++;
		}

		private void expect(char expected) throws IOException {
			if (pos >= input.length() || input.charAt(pos) != expected) {
				throw error("Expected '" + expected + "'");
			}
			pos++;
		}

		private static boolean isBareKey(char c) {
			return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
		}

		private IOException error(String message) {
			int line = 1;
			for (int i = 0; i < pos && i < input.length(); i++) {
				if (input.charAt(i) == '\n') line++;
			}
			return new IOException("Invalid TOML in " + source + " at line " + line + ": " + message);
		}
	}
}
