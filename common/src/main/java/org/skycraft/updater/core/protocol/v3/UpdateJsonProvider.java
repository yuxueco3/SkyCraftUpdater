package org.skycraft.updater.core.protocol.v3;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.IOUtils;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.ManifestGenerator;
import org.skycraft.updater.core.data.UpdateManifest;

/**
 * 清单式更新（v3）的服务端实现。
 *
 * <p>只认工作目录下的 update.json：文件清单、哈希、删除规则全由它决定。
 * 修改 update.json 后无需重启，下一次请求会按 mtime 自动重新加载。</p>
 *
 * <p>下载地址为 /v3/file?sha256=xxx；首次请求时校验磁盘文件哈希，清单与实际
 * 文件不一致就拒绝下发，避免客户端拿到坏文件。</p>
 */
public final class UpdateJsonProvider {
	private final Logger logger;
	private final Path clientPath;
	private final Path manifestPath;
	private final Path rulesPath;
	private static final long REGENERATE_INTERVAL_MS = 5000L;
	/** 目录结构没变化时，最长多久做一次全量重建（兜底"原地改文件内容"这种签名看不出来的情况）。 */
	private static final long FULL_SCAN_INTERVAL_MS = 60000L;
	private long lastGenerate = Long.MIN_VALUE / 2;
	private long lastFullScan = Long.MIN_VALUE / 2;
	private String lastSignature;
	private IOException generationFailure;
	private final Set<String> pendingMissing = new LinkedHashSet<>();
	private long missingSince;
	private List<Path> listedFiles = new ArrayList<>();

	private byte[] cachedJson;
	private long cachedModified = Long.MIN_VALUE;
	private long cachedSize = -1L;
	private Map<String, Path> hashToPath = new HashMap<>();
	private final Map<String, long[]> verified = new HashMap<>();

	public UpdateJsonProvider(Logger logger, Path clientPath, Path manifestPath) {
		this.logger = logger;
		this.clientPath = clientPath.toAbsolutePath().normalize();
		this.manifestPath = manifestPath.toAbsolutePath().normalize();
		Path parent = this.manifestPath.getParent();
		this.rulesPath = parent == null
			? null
			: parent.resolve(ManifestGenerator.DEFAULT_RULES_FILE);
	}

	public Path getManifestPath() {
		return manifestPath;
	}

	/** A 404 is reserved for a genuinely legacy installation. Never publish a partial list. */
	public synchronized byte[] manifest() throws IOException {
		maybeGenerate();
		byte[] result = ensureLoaded();
		if (result == null) {
			if (cachedJson != null || !Files.notExists(rulesPath) || !Files.notExists(manifestPath)) {
				throw new IOException("Configured v3 manifest is unavailable");
			}
			return null;
		}
		// Check the complete list, including duplicate hashes, even on cache hits.
		// A restored file becomes available without having to touch update.json.
		for (Path path : listedFiles) {
			if (!Files.isRegularFile(path)) {
				throw new IOException("Missing file in published manifest: " + path);
			}
		}
		// Any complete observation ends the pending absence, including cache hits.
		pendingMissing.clear();
		return result;
	}

	/**
	 * 若存在 update-rules.json 且 autoGenerate 为真，则按规则重建 update.json。
	 * 带 5 秒节流，避免客户端反复拉清单时重复扫描目录。
	 */
	private void maybeGenerate() throws IOException {
		if (Files.notExists(rulesPath)) {
			generationFailure = null;
			lastGenerate = Long.MIN_VALUE / 2;
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastGenerate < REGENERATE_INTERVAL_MS) {
			if (generationFailure != null) {
				throw generationFailure;
			}
			return;
		}
		lastGenerate = now;
		try {
			byte[] raw = Files.readAllBytes(rulesPath);
			ManifestGenerator.Rules rules = ManifestGenerator.Rules.parse(raw);
			if (!rules.isAutoGenerate()) {
				lastSignature = null;
			} else {
				String tree = treeSignature(rules);
				String signature = tree == null ? null : DigestUtils.sha256Hex(raw) + tree;
				if (!pendingMissing.isEmpty() || signature == null || !signature.equals(lastSignature)
					|| now - lastFullScan >= FULL_SCAN_INTERVAL_MS || !Files.isRegularFile(manifestPath)) {
					int count = ManifestGenerator.generate(logger, clientPath, manifestPath, rules, false,
						files -> confirmRemovals(files, rules, now));
					if (count == 0) {
						generationFailure = null;
						// manifest() checks the old published paths even during the throttle window.
						return;
					}
					lastSignature = signature;
					lastFullScan = now;
				}
			}
			generationFailure = null;
		} catch (IOException | RuntimeException e) {
			lastSignature = null;
			generationFailure = new IOException("Cannot generate a complete v3 manifest", e);
			throw generationFailure;
		}
	}

	/**
	 * Automatic scans can overlap a deployment. Require a second observation of the
	 * same missing paths after one full-scan interval. Explicit deletes, edits to
	 * include/exclude on present files and a manually published manifest take effect directly.
	 */
	private boolean confirmRemovals(List<UpdateManifest.File> next, ManifestGenerator.Rules rules, long now)
		throws IOException {
		if (Files.notExists(manifestPath)) {
			return true;
		}
		UpdateManifest published = UpdateManifest.parse(Files.readAllBytes(manifestPath));
		Set<String> present = new LinkedHashSet<>();
		for (UpdateManifest.File file : next) {
			present.add(file.getPath());
		}
		for (String path : rules.getDelete()) {
			try {
				present.add(Paths.get(path.replace('\\', '/')).normalize().toString().replace('\\', '/'));
			} catch (InvalidPathException ignored) {
				present.add(path.replace('\\', '/'));
			}
		}
		Set<String> missing = new LinkedHashSet<>();
		for (UpdateManifest.File old : published.getFiles()) {
			String name = old.getPath();
			if (!present.contains(name) && !Files.isRegularFile(clientPath.resolve(name))) {
				missing.add(name);
			}
		}
		if (missing.isEmpty()) {
			return true;
		}
		if (!missing.equals(pendingMissing)) {
			pendingMissing.clear();
			pendingMissing.addAll(missing);
			missingSince = now;
			logger.warning("Deferring publication of " + missing.size() + " missing files pending a second scan");
			return false;
		}
		return now - missingSince >= FULL_SCAN_INTERVAL_MS;
	}

	/**
	 * 便宜的"目录变化"指纹：只看 include 根目录下两层（文件数 + 最新 mtime）。
	 *
	 * <p>新增、删除、替换文件都会改变它；代价是几百次 stat，而不是把整个目录 walk 一遍
	 * 再比对/重写 update.json 与 update-cache.json。原地改文件内容最多延迟
	 * {@value #FULL_SCAN_INTERVAL_MS} 毫秒被发现。读不到时返回 null，调用方会走全量重建。</p>
	 */
	private String treeSignature(ManifestGenerator.Rules rules) {
		Set<String> roots = new LinkedHashSet<>();
		for (String pattern : rules.getInclude()) {
			if (pattern == null) {
				continue;
			}
			String text = pattern.trim().replace('\\', '/');
			int cut = text.length();
			for (int i = 0; i < text.length(); i++) {
				char c = text.charAt(i);
				if (c == '/' || c == '*' || c == '?') {
					cut = i;
					break;
				}
			}
			if (cut > 0) {
				roots.add(text.substring(0, cut));
			}
		}
		StringBuilder sb = new StringBuilder();
		for (String root : roots) {
			Path dir = clientPath.resolve(root);
			if (!Files.isDirectory(dir)) {
				sb.append(root).append("=-;");
				continue;
			}
			long count = 0L;
			long maxModified = Long.MIN_VALUE;
			try (Stream<Path> stream = Files.walk(dir, 2)) {
				for (Path path : (Iterable<Path>) stream::iterator) {
					count++;
					long modified = Files.getLastModifiedTime(path).toMillis();
					if (modified > maxModified) {
						maxModified = modified;
					}
				}
			} catch (IOException e) {
				return null;
			}
			sb.append(root).append('=').append(count).append('/').append(maxModified).append(';');
		}
		return sb.length() == 0 ? null : sb.toString();
	}

	/** 仅加载（不重建）：文件缺失返回 null，mtime/size 变化时重新解析。 */
	private byte[] ensureLoaded() throws IOException {
		if (!Files.isRegularFile(manifestPath)) {
			return null;
		}
		long modified = Files.getLastModifiedTime(manifestPath).toMillis();
		long size = Files.size(manifestPath);
		if (cachedJson == null || modified != cachedModified || size != cachedSize) {
			reload(modified, size);
		}
		return cachedJson;
	}

	private void reload(long modified, long size) throws IOException {
		byte[] json = Files.readAllBytes(manifestPath);
		UpdateManifest manifest = UpdateManifest.parse(json);

		Map<String, Path> map = new HashMap<>();
		List<Path> paths = new ArrayList<>();
		for (UpdateManifest.File file : manifest.getFiles()) {
			Path path = clientPath.resolve(file.getPath()).normalize();
			if (!path.startsWith(clientPath)) {
				throw new IOException("Invalid manifest path: " + file.getPath());
			}
			paths.add(path);
			map.put(file.getSha256(), path);
		}
		listedFiles = paths;
		cachedJson = json;
		cachedModified = modified;
		cachedSize = size;
		hashToPath = map;
		verified.clear();
		logger.log(Level.INFO, "Loaded update.json: " + paths.size() + " file(s)");
	}

	/** 按 sha256 找到源文件；未在清单中出现则返回 null。 */
	public synchronized Path resolve(String sha256) throws IOException {
		if (ensureLoaded() == null || sha256 == null) {
			return null;
		}
		return hashToPath.get(sha256.toLowerCase(Locale.ROOT));
	}

	/**
	 * 校验磁盘文件与清单声明一致。缓存按 (sha256, mtime, size) 记录，
	 * 文件一旦被改动就会重新计算，避免"改完文件忘了重新生成清单"时继续下发坏文件。
	 */
	public synchronized boolean verify(Path path, String sha256) {
		String key = sha256.toLowerCase(Locale.ROOT);
		try {
			long modified = Files.getLastModifiedTime(path).toMillis();
			long size = Files.size(path);
			long[] cached = verified.get(key);
			if (cached != null && cached[0] == modified && cached[1] == size) {
				return true;
			}
			String actual = ClientData.sha256(path);
			if (!actual.equalsIgnoreCase(key)) {
				logger.log(Level.SEVERE, "File hash mismatch, update.json is stale: " + path
					+ " expected " + key + " but was " + actual);
				verified.remove(key);
				return false;
			}
			verified.put(key, new long[] {modified, size});
			return true;
		} catch (IOException e) {
			logger.log(Level.SEVERE, "Could not read file for verification: " + path, e);
			return false;
		}
	}

	public void copy(Path path, OutputStream out) throws IOException {
		try (InputStream in = Files.newInputStream(path)) {
			IOUtils.copy(in, out);
		}
	}
}
