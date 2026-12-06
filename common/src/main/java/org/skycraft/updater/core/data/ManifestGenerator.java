package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.skycraft.updater.utils.ModJarUtils;

/**
 * 扫描客户端目录生成 update.json（schema 1）。
 *
 * <p>规则来自 update-rules.json：include/exclude 决定哪些路径进清单，
 * allow/delete 原样写进 policy。哈希按 (路径, 大小, 修改时间) 缓存到
 * update-cache.json，未改动的文件不会重复计算，二次生成通常不到 1 秒。</p>
 */
public final class ManifestGenerator {
	public static final String DEFAULT_RULES_FILE = "update-rules.json";
	public static final String CACHE_FILE = "update-cache.json";
	public static final int SCHEMA = 1;

	private static final List<String> DEFAULT_INCLUDE = Collections.unmodifiableList(Arrays.asList(
		"mods/**", "config/**", "shaderpacks/**", "resourcepacks/**"));
	private static final List<String> DEFAULT_EXCLUDE = Collections.unmodifiableList(Arrays.asList(
		"**/*.log", "**/*.bak", "**/.git/**"));

	private ManifestGenerator() {
	}

	/** update-rules.json 的内容；文件不存在时用默认规则。 */
	public static final class Rules {
		private boolean autoGenerate = true;
		private String name;
		private List<String> include = DEFAULT_INCLUDE;
		private List<String> exclude = DEFAULT_EXCLUDE;
		private List<String> allow = Collections.emptyList();
		private List<String> delete = Collections.emptyList();

		public boolean isAutoGenerate() {
			return autoGenerate;
		}

		public String getName() {
			return name;
		}

		public List<String> getInclude() {
			return include;
		}

		public List<String> getExclude() {
			return exclude;
		}

		public List<String> getAllow() {
			return allow;
		}

		public List<String> getDelete() {
			return delete;
		}

		public static Rules defaults() {
			return new Rules();
		}

		public Rules withName(String name) {
			this.name = name;
			return this;
		}

		public static Rules parse(byte[] json) throws IOException {
			Rules rules = new Rules();
			List<String> include = new ArrayList<>();
			List<String> exclude = new ArrayList<>();
			List<String> allow = new ArrayList<>();
			List<String> delete = new ArrayList<>();
			boolean hasInclude = false;
			boolean hasExclude = false;

			try (JsonReader reader = new JsonReader(new StringReader(new String(json, StandardCharsets.UTF_8)))) {
				reader.beginObject();
				while (reader.hasNext()) {
					String field = reader.nextName();
					switch (field) {
						case "autoGenerate":
							rules.autoGenerate = reader.nextBoolean();
							break;
						case "name":
							rules.name = reader.nextString();
							break;
						case "include":
							readStringArray(reader, include);
							hasInclude = true;
							break;
						case "exclude":
							readStringArray(reader, exclude);
							hasExclude = true;
							break;
						case "allow":
							readStringArray(reader, allow);
							break;
						case "delete":
							readStringArray(reader, delete);
							break;
						default:
							reader.skipValue();
					}
				}
				reader.endObject();
			}

			if (hasInclude) {
				rules.include = Collections.unmodifiableList(include);
			}
			if (hasExclude) {
				// 默认排除项始终生效，避免误把日志/备份打进清单
				List<String> merged = new ArrayList<>(DEFAULT_EXCLUDE);
				for (String pattern : exclude) {
					if (!merged.contains(pattern)) {
						merged.add(pattern);
					}
				}
				rules.exclude = Collections.unmodifiableList(merged);
			}
			rules.allow = Collections.unmodifiableList(allow);
			rules.delete = Collections.unmodifiableList(delete);
			return rules;
		}
	}

	/**
	 * 生成 update.json 并写盘（内容未变化时不重写，避免 mtime 抖动）。
	 *
	 * @return 清单中的文件数
	 */
	public static int generate(Logger logger, Path root, Path out, Rules rules, boolean verbose) throws IOException {
		Path base = root.toAbsolutePath().normalize();
		if (!Files.isDirectory(base)) {
			throw new IOException("Client directory does not exist: " + base);
		}
		Path outFile = out.toAbsolutePath().normalize();
		Path cacheFile = outFile.resolveSibling(CACHE_FILE);

		Map<String, CachedHash> cache = loadCache(cacheFile);
		Map<String, CachedHash> nextCache = new HashMap<>();
		List<UpdateFile> files = new ArrayList<>();

		Pattern include = compile(rules.getInclude());
		Pattern exclude = compile(rules.getExclude());

		long hashed = 0L;
		long reused = 0L;
		int unrepresentable = 0;
		try (Stream<Path> stream = Files.walk(base)) {
			for (Path path : (Iterable<Path>) stream::iterator) {
				if (!Files.isRegularFile(path)) {
					continue;
				}
				String relative = base.relativize(path).toString().replace('\\', '/');
				if (!include.matcher(relative).matches() || exclude.matcher(relative).matches()) {
					continue;
				}
				if (!isAddressable(base, path, relative)) {
					// 名字不是合法 UTF-8（例如从 Windows 以 GBK 解压出来的"·"）：这里能算哈希，
					// 但写进 JSON 会变成 U+FFFD，服务端再也按名字找不回这个文件，客户端必然 404。
					unrepresentable++;
					logger.log(Level.WARNING, "Skipping \"" + relative.replace('\uFFFD', '?')
						+ "\": the file name is not valid UTF-8, clients could never download it"
						+ " (rename it to ASCII or valid UTF-8)");
					continue;
				}
				long size = Files.size(path);
				long modified = Files.getLastModifiedTime(path).toMillis();
				CachedHash cached = cache.get(relative);
				String hash;
				String modid;
				if (cached != null && cached.size == size && cached.modified == modified) {
					hash = cached.sha256;
					modid = cached.modid;
					reused++;
				} else {
					hash = sha256(path);
					modid = isModJar(relative) ? ModJarUtils.readModId(path) : null;
					hashed++;
				}
				nextCache.put(relative, new CachedHash(size, modified, hash, modid));
				files.add(new UpdateFile(relative, hash, size, false, modid));
				if (verbose) {
					logger.log(Level.INFO, hash + "  " + size + "  " + relative);
				}
			}
		}

		files.sort(Comparator.comparing(UpdateFile::getPath));
		if (files.isEmpty()) {
			throw new IOException("No files matched include/exclude rules under " + base);
		}

		Map<String, String> modIds = new java.util.HashMap<>();
		for (UpdateFile file : files) {
			String modid = file.getModid();
			if (modid == null) {
				continue;
			}
			String key = modid.toLowerCase();
			String previousPath = modIds.put(key, file.getPath());
			if (previousPath != null) {
				logger.log(Level.WARNING, "Manifest contains two jars with the same modid \"" + modid
					+ "\": \"" + previousPath + "\" and \"" + file.getPath() + "\" (clients would load duplicates)");
			}
		}

		byte[] json = render(rules, files);
		boolean changed = !Files.isRegularFile(outFile) || Files.size(outFile) != json.length
			|| !Arrays.equals(Files.readAllBytes(outFile), json);
		if (changed) {
			Path tmp = outFile.resolveSibling(outFile.getFileName().toString() + ".tmp");
			Files.write(tmp, json);
			moveIntoPlace(tmp, outFile);
		}
		saveCache(cacheFile, nextCache);

		long total = 0L;
		for (UpdateFile file : files) {
			total += file.getSize();
		}
		if (unrepresentable > 0) {
			logger.log(Level.WARNING, unrepresentable + " file(s) were left out of the manifest because their names"
				+ " are not valid UTF-8 and cannot be addressed by clients; rename them and regenerate");
		}
		logger.log(Level.INFO, "Wrote " + outFile + ": " + files.size() + " file(s), "
			+ String.format("%.2f", total / 1048576.0) + " MiB, hashed " + hashed + ", reused " + reused
			+ (changed ? "" : ", unchanged"));
		return files.size();
	}

	private static byte[] render(Rules rules, List<UpdateFile> files) throws IOException {
		return renderManifest(rules.getName(), rules.getAllow(), rules.getDelete(), files);
	}

	/**
	 * 把 policy 与文件表渲染成 update.json 的字节。
	 *
	 * <p>单独暴露出来，供 {@code UpdateJsonProvider} 剔除"清单里有、磁盘上没有"的条目后重新渲染。</p>
	 *
	 * @param name 清单名（可空，仅作展示）
	 */
	public static byte[] renderManifest(String name, List<String> allow, List<String> delete,
		List<UpdateFile> files) throws IOException {
		StringWriter out = new StringWriter();
		JsonWriter writer = new JsonWriter(out);
		writer.setIndent("  ");
		writer.beginObject();
		writer.name("schema").value(SCHEMA);
		if (name != null) {
			writer.name("name").value(name);
		}
		writer.name("hashAlg").value("sha256");
		writer.name("policy").beginObject();
		writer.name("allow").beginArray();
		for (String entry : allow) {
			writer.value(entry);
		}
		writer.endArray();
		writer.name("delete").beginArray();
		for (String entry : delete) {
			writer.value(entry);
		}
		writer.endArray();
		writer.endObject();
		writer.name("files").beginArray();
		for (UpdateFile file : files) {
			writer.beginObject();
			writer.name("path").value(file.getPath());
			writer.name("sha256").value(file.getSha256());
			writer.name("size").value(file.getSize());
			if (file.getModid() != null) {
				writer.name("modid").value(file.getModid());
			}
			writer.endObject();
		}
		writer.endArray();
		writer.endObject();
		writer.flush();
		return (out.toString() + "\n").getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * 路径能不能"写进 JSON 再读回来仍然指向同一个文件"。
	 *
	 * <p>非法 UTF-8 的文件名（比如 Windows 上用 GBK 解压出来的 {@code ·}）在 Java 里会被解码成
	 * U+FFFD；再按 UTF-8 编回去就和磁盘上的字节不一致，于是清单里列得出、却永远拿不到。</p>
	 */
	private static boolean isAddressable(Path base, Path path, String relative) {
		if (relative.indexOf('\uFFFD') >= 0) {
			return false;
		}
		try {
			return base.resolve(relative).equals(path);
		} catch (RuntimeException e) {
			return false;
		}
	}

	/** 把 glob 编译成一个「要么全匹配」的正则：** 跨目录，* 不跨目录。 */
	static Pattern compile(List<String> patterns) {
		StringBuilder combined = new StringBuilder();
		for (String pattern : patterns) {
			if (pattern == null || pattern.trim().isEmpty()) {
				continue;
			}
			if (combined.length() > 0) {
				combined.append('|');
			}
			combined.append(globToRegex(pattern.trim()));
		}
		if (combined.length() == 0) {
			return Pattern.compile("(?!)");
		}
		return Pattern.compile("^(?:" + combined + ")$");
	}

	/** 单条 glob 转正则（不含首尾锚点）。 */
	static String globToRegex(String pattern) {
		String value = pattern.replace('\\', '/');
		int start = 0;
		int end = value.length();
		while (start < end && value.charAt(start) == '/') {
			start++;
		}
		while (end > start && value.charAt(end - 1) == '/') {
			end--;
		}
		value = value.substring(start, end);

		StringBuilder sb = new StringBuilder();
		int i = 0;
		while (i < value.length()) {
			char c = value.charAt(i);
			if (c == '*') {
				if (i + 1 < value.length() && value.charAt(i + 1) == '*') {
					i += 2;
					if (i < value.length() && value.charAt(i) == '/') {
						i++;
						sb.append("(?:.*/)?");
					} else {
						sb.append(".*");
					}
					continue;
				}
				sb.append("[^/]*");
			} else if (c == '?') {
				sb.append("[^/]");
			} else {
				sb.append(Pattern.quote(String.valueOf(c)));
			}
			i++;
		}
		return sb.toString();
	}

	private static void readStringArray(JsonReader reader, List<String> out) throws IOException {
		reader.beginArray();
		while (reader.hasNext()) {
			out.add(reader.nextString());
		}
		reader.endArray();
	}

	private static String sha256(Path path) throws IOException {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			try (java.io.InputStream in = Files.newInputStream(path)) {
				byte[] buffer = new byte[1024 * 256];
				int len;
				while ((len = in.read(buffer)) >= 0) {
					digest.update(buffer, 0, len);
				}
			}
			return toHex(digest.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IOException("SHA-256 not available", e);
		}
	}

	private static String toHex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16));
			sb.append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	private static void moveIntoPlace(Path source, Path target) throws IOException {
		try {
			Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
				java.nio.file.StandardCopyOption.ATOMIC_MOVE);
		} catch (java.nio.file.AtomicMoveNotSupportedException e) {
			Files.move(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static final class CachedHash {
		private final long size;
		private final long modified;
		private final String sha256;
		private final String modid;

		private CachedHash(long size, long modified, String sha256, String modid) {
			this.size = size;
			this.modified = modified;
			this.sha256 = sha256;
			this.modid = modid;
		}
	}

	private static Map<String, CachedHash> loadCache(Path cacheFile) {
		Map<String, CachedHash> cache = new HashMap<>();
		if (!Files.isRegularFile(cacheFile)) {
			return cache;
		}
		try (JsonReader reader = new JsonReader(new java.io.InputStreamReader(
			Files.newInputStream(cacheFile), StandardCharsets.UTF_8))) {
			reader.beginObject();
			while (reader.hasNext()) {
				String path = reader.nextName();
				reader.beginArray();
				long size = reader.nextLong();
				long modified = reader.nextLong();
				String hash = reader.nextString();
				String modid = null;
				if (reader.hasNext()) {
					if (reader.peek() == JsonToken.NULL) {
						reader.nextNull();
					} else {
						modid = reader.nextString();
					}
				}
				while (reader.hasNext()) {
					reader.skipValue();
				}
				reader.endArray();
				cache.put(path, new CachedHash(size, modified, hash, modid));
			}
			reader.endObject();
		} catch (IOException | RuntimeException e) {
			return new HashMap<>();
		}
		return cache;
	}

	private static void saveCache(Path cacheFile, Map<String, CachedHash> cache) throws IOException {
		StringWriter out = new StringWriter();
		JsonWriter writer = new JsonWriter(out);
		writer.beginObject();
		for (Map.Entry<String, CachedHash> entry : cache.entrySet()) {
			writer.name(entry.getKey());
			writer.beginArray();
			writer.value(entry.getValue().size);
			writer.value(entry.getValue().modified);
			writer.value(entry.getValue().sha256);
			if (entry.getValue().modid == null) {
				writer.nullValue();
			} else {
				writer.value(entry.getValue().modid);
			}
			writer.endArray();
		}
		writer.endObject();
		writer.flush();
		Path tmp = cacheFile.resolveSibling(cacheFile.getFileName().toString() + ".tmp");
		Files.write(tmp, out.toString().getBytes(StandardCharsets.UTF_8));
		moveIntoPlace(tmp, cacheFile);
	}

	/** mods 目录下的 jar 才需要读 modid（用于客户端识别"同一个 mod 的旧版本"）。 */
	private static boolean isModJar(String relative) {
		String lower = relative.toLowerCase();
		return lower.startsWith("mods/") && lower.endsWith(".jar");
	}
}
