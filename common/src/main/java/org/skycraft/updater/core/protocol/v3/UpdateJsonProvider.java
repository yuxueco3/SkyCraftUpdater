package org.skycraft.updater.core.protocol.v3;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.io.IOUtils;
import org.skycraft.updater.core.data.ManifestGenerator;
import org.skycraft.updater.core.data.UpdateFile;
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

	/** 返回清单原始字节；文件不存在返回 null，存在 update-rules.json 时先自动重建。 */
	public synchronized byte[] manifest() throws IOException {
		maybeGenerate();
		return ensureLoaded();
	}

	/**
	 * 若存在 update-rules.json 且 autoGenerate 为真，则按规则重建 update.json。
	 * 带 5 秒节流，避免客户端反复拉清单时重复扫描目录。
	 */
	private void maybeGenerate() {
		if (!Files.isRegularFile(rulesPath)) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastGenerate < REGENERATE_INTERVAL_MS) {
			return;
		}
		lastGenerate = now;

		ManifestGenerator.Rules rules;
		try {
			rules = ManifestGenerator.Rules.parse(Files.readAllBytes(rulesPath));
		} catch (IOException | RuntimeException e) {
			logger.log(Level.SEVERE, "Could not parse " + rulesPath + ", keeping existing manifest", e);
			return;
		}
		if (!rules.isAutoGenerate()) {
			return;
		}

		String signature = treeSignature(rules);
		if (signature != null && signature.equals(lastSignature) && now - lastFullScan < FULL_SCAN_INTERVAL_MS) {
			// 清单根目录两层的文件数/最新 mtime 都没变：跳过整棵树的重扫（不再写 update-cache.json）
			return;
		}
		try {
			ManifestGenerator.generate(logger, clientPath, manifestPath, rules, false);
			lastSignature = signature;
			lastFullScan = now;
		} catch (IOException e) {
			logger.log(Level.SEVERE, "Could not generate " + manifestPath + ", keeping existing manifest", e);
		}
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
		List<UpdateFile> usable = new ArrayList<>();
		int problems = 0;
		for (UpdateFile file : manifest.getFiles()) {
			Path path = clientPath.resolve(file.getPath()).normalize();
			if (!path.startsWith(clientPath)) {
				logger.log(Level.WARNING, "Ignoring entry outside client directory: " + file.getPath());
				problems++;
				continue;
			}
			if (!Files.isRegularFile(path)) {
				logger.log(Level.WARNING, "Entry listed in update.json but missing on disk: " + file.getPath());
				problems++;
				continue;
			}
			map.put(file.getSha256(), path);
			usable.add(file);
		}

		// 不可用的条目不能再发出去：客户端拿到的每条都会 404，而补丁进程会因为一个 404 让整批更新失败。
		if (problems > 0 && usable.isEmpty() && !manifest.getFiles().isEmpty()) {
			// 全部条目都对不上：多半是 client/ 被清空或整体改名了。绝不能下发空清单，
			// 否则客户端会按"清单消失即删除"把所有托管的文件全删掉。
			throw new IOException("None of the " + problems + " entries in " + manifestPath
				+ " exist under " + clientPath + "; refusing to serve an empty manifest");
		}
		cachedJson = problems == 0
			? json
			: ManifestGenerator.renderManifest(null, manifest.getAllow(), manifest.getDelete(), usable);
		if (problems > 0) {
			logger.log(Level.WARNING, "Serving update.json without " + problems
				+ " unusable entr(ies); rename or restore those files so they become distributable");
		}
		cachedModified = modified;
		cachedSize = size;
		hashToPath = map;
		verified.clear();
		logger.log(Level.INFO, "Loaded update.json: " + map.size() + " file(s), " + problems + " problem(s)");
	}

	/** 按 sha256 找到源文件；未在清单中出现则返回 null。 */
	public synchronized Path resolve(String sha256) throws IOException {
		ensureLoaded();
		if (sha256 == null) {
			return null;
		}
		return hashToPath.get(sha256.toLowerCase());
	}

	/**
	 * 校验磁盘文件与清单声明一致。缓存按 (sha256, mtime, size) 记录，
	 * 文件一旦被改动就会重新计算，避免"改完文件忘了重新生成清单"时继续下发坏文件。
	 */
	public synchronized boolean verify(Path path, String sha256) {
		try {
			long modified = Files.getLastModifiedTime(path).toMillis();
			long size = Files.size(path);
			long[] cached = verified.get(sha256);
			if (cached != null && cached[0] == modified && cached[1] == size) {
				return true;
			}
			try (InputStream in = Files.newInputStream(path)) {
				String actual = DigestUtils.sha256Hex(in);
				if (!actual.equalsIgnoreCase(sha256)) {
					logger.log(Level.SEVERE, "File hash mismatch, update.json is stale: " + path
						+ " expected " + sha256 + " but was " + actual);
					verified.remove(sha256);
					return false;
				}
			}
			verified.put(sha256, new long[] {modified, size});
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
