package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.skycraft.updater.utils.ModJarUtils;

/**
 * 扫描客户端目录生成 update.json（schema 1）。哈希复用 {@link LocalCache}。
 */
public final class ManifestGenerator {
	public static final String DEFAULT_RULES_FILE = "update-rules.json";
	public static final int SCHEMA = 1;

	private static final List<String> DEFAULT_INCLUDE = Collections.unmodifiableList(Arrays.asList(
		"mods/**", "config/**", "shaderpacks/**", "resourcepacks/**"));
	private static final List<String> DEFAULT_EXCLUDE = Collections.unmodifiableList(Arrays.asList(
		"**/*.log", "**/*.bak", "**/.git/**",
		"config/SkyCraftUpdater/update.json",
		"config/SkyCraftUpdater/update-cache.json",
		"config/SkyCraftUpdater/update-state.json",
		"config/SkyCraftUpdater/update-applied.json",
		"config/SkyCraftUpdater/temp/**",
		"config/SkyCraftUpdater/skycraft-updater*.log"));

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
					switch (reader.nextName()) {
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

	@FunctionalInterface
	public interface PublicationGuard {
		boolean canPublish(List<UpdateManifest.File> files) throws IOException;
	}

	public static int generate(Logger logger, Path root, Path out, Rules rules, boolean verbose) throws IOException {
		return generate(logger, root, out, rules, verbose, files -> true);
	}

	/** Returns zero if the automatic publisher defers a removal. The current manifest stays intact. */
	public static int generate(Logger logger, Path root, Path out, Rules rules, boolean verbose,
							   PublicationGuard guard) throws IOException {
		Path base = root.toAbsolutePath().normalize();
		if (!Files.isDirectory(base)) {
			throw new IOException("Client directory does not exist: " + base);
		}
		Path outFile = out.toAbsolutePath().normalize();
		Path cacheFile = outFile.resolveSibling(LocalCache.FILE_NAME);

		LocalCache cache = LocalCache.load(cacheFile);
		LocalCache nextCache = LocalCache.empty();
		List<UpdateManifest.File> files = new ArrayList<>();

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
				if (ClientData.isRuntimePath(relative)
					|| !include.matcher(relative).matches() || exclude.matcher(relative).matches()) {
					continue;
				}
				if (!isAddressable(base, path, relative)) {
					unrepresentable++;
					logger.log(Level.WARNING, "Skipping \"" + relative.replace('\uFFFD', '?')
						+ "\": the file name is not valid UTF-8, clients could never download it"
						+ " (rename it to ASCII or valid UTF-8)");
					continue;
				}
				long size = Files.size(path);
				long modified = Files.getLastModifiedTime(path).toMillis();
				LocalCache.Entry cached = cache.get(relative);
				String hash;
				String modid;
				if (cached != null && cached.getSize() == size && cached.getModified() == modified
					&& cached.getSha256() != null) {
					hash = cached.getSha256();
					modid = cached.getModid();
					reused++;
				} else {
					hash = ClientData.sha256(path);
					modid = ClientData.isModJar(relative) ? ModJarUtils.readModId(path) : null;
					hashed++;
				}
				nextCache.put(relative, size, modified, hash, modid);
				files.add(new UpdateManifest.File(relative, hash, size, modid));
				if (verbose) {
					logger.log(Level.INFO, hash + "  " + size + "  " + relative);
				}
			}
		}

		files.sort(Comparator.comparing(UpdateManifest.File::getPath));
		if (files.isEmpty()) {
			throw new IOException("No files matched include/exclude rules under " + base);
		}

		Map<String, String> modIds = new HashMap<>();
		for (UpdateManifest.File file : files) {
			String modid = file.getModid();
			if (modid == null) {
				continue;
			}
			String previousPath = modIds.put(modid.toLowerCase(Locale.ROOT), file.getPath());
			if (previousPath != null) {
				logger.log(Level.WARNING, "Manifest contains two jars with the same modid \"" + modid
					+ "\": \"" + previousPath + "\" and \"" + file.getPath() + "\" (clients would load duplicates)");
			}
		}

		if (!guard.canPublish(Collections.unmodifiableList(files))) {
			return 0;
		}
		byte[] json = renderManifest(rules.getName(), rules.getAllow(), rules.getDelete(), files);
		boolean changed = !Files.isRegularFile(outFile) || Files.size(outFile) != json.length
			|| !Arrays.equals(Files.readAllBytes(outFile), json);
		if (changed) {
			ClientData.writeAtomic(outFile, json);
		}
		nextCache.save(cacheFile);

		long total = 0L;
		for (UpdateManifest.File file : files) {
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

	public static byte[] renderManifest(String name, List<String> allow, List<String> delete,
		List<UpdateManifest.File> files) throws IOException {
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
		for (UpdateManifest.File file : files) {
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
}
