package org.skycraft.updater.core;

import com.google.gson.stream.JsonReader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.LocalCache;
import org.skycraft.updater.core.data.UpdateManifest;
import org.skycraft.updater.core.data.UpdateState;
import org.skycraft.updater.core.protocol.ProtocolHandler;
import org.skycraft.updater.utils.ModJarUtils;
import org.skycraft.updater.utils.PathUtils;

public final class Updater implements Runnable {
	private final Logger logger;
	private final InetSocketAddress address;
	private final Path patcherPath;
	private final Path clientPath;
	private final List<Pattern> ignorePatterns = new ArrayList<>();
	private final Runnable exitJava;
	private final String authKey;
	private final boolean useHttps;
	/** 更新器自己的 modid，小写；用于清理自我更新留下的旧 jar。 */
	private final String selfModId;
	private UpdateState state;

	/**
	 * @param selfModId 更新器自己的 modid（如 {@code "updater"}）。非空时即使服务端不再分发它，
	 *                  也会清理 mods 下同 modid 的其它 jar —— 自我更新最容易留下这种残留。
	 */
	public Updater(Logger logger, InetSocketAddress address, Path patcherPath, Path clientPath, List<String> ignores,
				   Runnable exitJava, String selfModId, String authKey, boolean useHttps) {
		this.logger = logger;
		this.address = address;
		this.patcherPath = patcherPath;
		this.clientPath = clientPath;
		this.exitJava = exitJava;
		this.authKey = UpdateAuth.normalize(authKey);
		this.useHttps = useHttps;
		this.selfModId = selfModId == null || selfModId.trim().isEmpty() ? null : selfModId.trim().toLowerCase(Locale.ROOT);
		for (String pattern : ignores) {
			// 通配符不能走 Paths.get（Windows 上 '*' 是非法字符会直接抛异常），这里只做正则预编译
			String text = pattern == null ? "" : pattern.trim().replace('\\', '/');
			if (!text.isEmpty()) {
				ignorePatterns.add(PathUtils.compileWildcard(matchCase(text)));
			}
		}
	}

	@Override
	public void run() {
		state = UpdateState.load(clientPath, logger);
		state.reconcileLastRun(clientPath, logger);
		state.pruneStale(clientPath);
		state.save(clientPath, logger);
		if (state.getIgnoredCount() > 0) {
			logger.log(Level.INFO, "Not managing " + state.getIgnoredCount()
				+ " file(s) with repeated download failures or local changes (see " + UpdateState.FILE_NAME + ")");
		}
		if (patcherPath != null && state.getIgnoredPaths().contains(relativePath(patcherPath))) {
			// 更新器自己的 jar 被"停止管理"后，无论服务端换多少版都不会再更新 —— 必须说清楚
			logger.log(Level.WARNING, "Self-update is suspended: \"" + relativePath(patcherPath)
				+ "\" has failed repeatedly or was overwritten locally."
				+ " Put the jar back into place manually, or delete " + ClientData.dir(clientPath).resolve(UpdateState.FILE_NAME)
				+ " to let the updater manage itself again.");
		}
		try {
			if (runManifestUpdate()) {
				return;
			}
		} catch (IOException | RuntimeException e) {
			logger.log(Level.WARNING, "V3 update unavailable; skipping this launch without mirroring", e);
			return;
		}
		logger.log(Level.INFO, "Falling back to legacy directory-mirror protocol");
		Map<String, ProtocolHandler.ManifestEntry> legacyManifest = downloadManifest();
		if (legacyManifest.isEmpty()) {
			logger.log(Level.WARNING, "No update manifest from " + describeServer()
				+ ", nothing will be updated this launch"
				+ " (check serverIp/serverPort in config/SkyCraftUpdater/updater.cfg)");
			return;
		}
		Map<Path, String> globalServerHashes = new HashMap<>();
		Map<Path, String> globalClientHashes = new HashMap<>();
		legacyManifest.forEach((category, entry) -> {
			logger.log(Level.INFO, "Checking update for category \"" + category + "\" at path \"" + entry.getPath() + "\"");
			downloadHashes(category, entry).ifPresent(serverHashes -> {
				if (serverHashes.isEmpty()) {
					logger.warning("Skipping empty legacy category " + category);
					return;
				}
				serverHashes.forEach((path, hash) -> logger.log(Level.INFO, "Server respond file \"" + path + "\" with hash \"" + hash + "\""));
				calcHashes(category, entry).ifPresent(clientHashes -> {
					clientHashes.forEach((path, hash) -> logger.log(Level.INFO, "Client found file \"" + path + "\" with hash \"" + hash + "\""));
					globalServerHashes.putAll(serverHashes);
					globalClientHashes.putAll(clientHashes);
				});
			});
		});
		updateFiles(globalServerHashes, globalClientHashes);
	}

	/** Only a real 404 on an instance with no v3 history permits directory mirroring. */
	private boolean runManifestUpdate() throws IOException {
		Path manifestFile = ClientData.dir(clientPath).resolve(LOCAL_MANIFEST);
		byte[] json = httpGet(V3_MANIFEST_PATH, 3000, 10000);
		if (json == null) {
			if (Files.notExists(manifestFile)) {
				return false;
			}
			logger.warning("V3 manifest disappeared; keeping the existing client and skipping this check");
			return true;
		}
		UpdateManifest manifest = UpdateManifest.parse(json);
		Map<String, String> previous = readManifestHashes(manifestFile);
		Path cacheFile = ClientData.dir(clientPath).resolve(LocalCache.FILE_NAME);
		LocalCache cache = LocalCache.load(cacheFile);

		// Apply delete before content reuse or registering a replacement. In particular,
		// a file that is going away cannot authorize deletion of the running updater.
		Set<Path> explicit = new HashSet<>();
		for (String name : manifest.getDelete()) {
			Path path = Paths.get(name);
			if (!protectedPath(path, manifest.getAllow())) {
				explicit.add(path);
				state.clearPending(name);
			}
		}
		List<UpdateManifest.File> active = new ArrayList<>();
		Set<String> managed = new HashSet<>();
		Set<String> managedTops = new HashSet<>();
		Set<String> modIds = new HashSet<>();
		for (UpdateManifest.File file : manifest.getFiles()) {
			String name = file.getPath();
			if (ClientData.isRuntimePath(name)) {
				logger.warning("Ignoring updater-owned runtime path: " + name);
				continue;
			}
			Path path = Paths.get(name);
			managedTops.add(topLevel(path));
			if (explicit.contains(path)) {
				continue;
			}
			active.add(file);
			managed.add(name);
			String id = modId(file);
			if (id != null) {
				modIds.add(id);
			}
		}
		Set<Path> existingManaged = existingManagedPaths(managed);
		Map<String, List<Path>> localMods = indexModIds(cache);
		Map<Long, List<Path>> bySize = null;
		Map<String, Path> materialized = new HashMap<>();
		Map<String, Path> ready = new HashMap<>();
		Map<String, Path> scheduled = new HashMap<>();
		Map<Path, String> updates = new LinkedHashMap<>();
		int fromCache = 0;
		for (UpdateManifest.File file : active) {
			String name = file.getPath();
			String expected = file.getSha256();
			String id = modId(file);
			Path path = Paths.get(name);
			Path target = resolveInClient(name);
			if (target == null || state.isIgnored(name, expected) || isOptedOut(name)) {
				continue;
			}
			boolean exists = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS);
			long size = exists ? Files.size(target) : -1;
			long modified = exists ? Files.getLastModifiedTime(target).toMillis() : -1;
			LocalCache.Entry cached = cache.get(name);
			boolean hit = exists && cached != null && cached.getSize() == size
				&& cached.getModified() == modified && expected.equalsIgnoreCase(cached.getSha256())
				&& expected.equalsIgnoreCase(previous.get(name));
			if (hit || expected.equalsIgnoreCase(sha256(target))) {
				if (hit) {
					fromCache++;
				}
				cache.put(name, size, modified, expected);
				if (id != null) {
					ready.putIfAbsent(id, path);
				}
				if (ClientData.isModJar(name)) {
					materialized.put(expected, path);
				}
				state.clearPending(name);
				continue;
			}
			if (id != null && hasProtectedStaleVersion(localMods, id, target, managed, existingManaged, manifest.getAllow())) {
				logger.warning("Keeping protected version instead of installing " + name);
				state.clearPending(name);
				continue;
			}
			if (ClientData.isModJar(name)) {
				if (materialized.containsKey(expected)) {
					logger.warning("Skipping duplicate mod content at " + name);
					continue;
				}
				if (bySize == null) {
					bySize = indexModJars();
				}
				Path duplicate = findDuplicate(bySize, target, expected, file.getSize(), managed, existingManaged);
				if (duplicate != null) {
					Path source = Paths.get(relativePath(duplicate));
					if (protectedPath(source, manifest.getAllow())) {
						logger.info("Leaving protected duplicate in place: " + source);
						continue;
					}
					if (!isRunningPatcher(duplicate) && !isRunningPatcher(target) && !exists) {
						try {
							Files.createDirectories(target.getParent());
							Files.move(duplicate, target);
							cache.remove(normalizeRelative(source));
							cache.put(name, Files.size(target), Files.getLastModifiedTime(target).toMillis(), expected);
							materialized.put(expected, path);
							if (id != null) {
								ready.putIfAbsent(id, path);
							}
							logger.info("Renamed " + source + " to " + name);
							continue;
						} catch (IOException e) {
							logger.log(Level.WARNING, "Could not reuse " + source + ", downloading instead", e);
						}
					}
				}
				materialized.put(expected, path);
			}
			updates.put(path, expected);
			if (id != null) {
				scheduled.putIfAbsent(id, path);
			}
		}

		// A stale counter alone never authorizes removal. Rebuild dependencies from the
		// effective manifest on every launch, including after a failed/cancelled patch.
		Set<Path> candidates = new HashSet<>(explicit);
		Set<String> vanished = new HashSet<>(previous.keySet());
		vanished.addAll(state.getUnlisted());
		for (String name : vanished) {
			Path path = Paths.get(name);
			if (managedTops.contains(topLevel(path)) && !managed.contains(name)) {
				candidates.add(path);
			}
		}
		for (Map.Entry<String, List<Path>> entry : localMods.entrySet()) {
			if (modIds.contains(entry.getKey()) || entry.getKey().equals(selfModId)) {
				for (Path path : entry.getValue()) {
					candidates.add(Paths.get(relativePath(path)));
				}
			}
		}

		Map<Path, Removal> removals = new LinkedHashMap<>();
		Set<String> eligible = new HashSet<>();
		Set<Path> skippedParents = new HashSet<>();
		Set<Path> blocked = new HashSet<>();
		for (String name : managed) {
			Path path = Paths.get(name);
			if (!updates.containsKey(path)) {
				for (Path p = path.getParent(); p != null; p = p.getParent()) {
					skippedParents.add(p);
				}
			}
		}
		for (Path path : candidates) {
			String name = normalizeRelative(path);
			Path absolute = resolveInClient(name);
			if (absolute == null || !Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)
				|| protectedPath(path, manifest.getAllow()) || isSameManagedPath(absolute, managed, existingManaged)) {
				continue;
			}
			boolean running = isRunningPatcher(absolute);
			String id = running ? selfModId : ClientData.isModJar(name) ? ModJarUtils.readModId(absolute) : null;
			if (running && id == null) {
				continue;
			}
			if (id != null) {
				id = id.toLowerCase(Locale.ROOT);
			}
			Removal removal = Removal.independent("");
			if (running || modIds.contains(id)) {
				Path replacement = ready.get(id);
				if (replacement != null && !id.equalsIgnoreCase(ModJarUtils.readModId(clientPath.resolve(replacement)))) {
					logger.warning("Existing replacement has the wrong modid: " + replacement);
					replacement = null;
				}
				if (replacement == null) {
					replacement = scheduled.get(id);
				}
				if (replacement == null || replacement.equals(path)
					|| (running && isRunningPatcher(clientPath.resolve(replacement)))) {
					logger.info("Keeping " + name + " until a replacement is available");
					continue;
				}
				removal = Removal.replacedBy(replacement, id);
			} else if (!explicit.contains(path) && !vanished.contains(name)
				&& !(id != null && id.equals(selfModId) && patcherPath != null && Files.isRegularFile(patcherPath))) {
				continue;
			}

			eligible.add(name);
			if (state.staleAttempts(name) >= MAX_STALE_ATTEMPTS) {
				logger.warning("Not retrying deletion of " + name + " after " + MAX_STALE_ATTEMPTS + " failures");
				continue;
			}
			if (!explicit.contains(path) && !running && !modIds.contains(id) && vanished.contains(name)) {
				state.markUnlisted(name);
			}
			// Preserve the old file and defer the entire migration while a sibling is
			// opted out or has exhausted its retries. Good siblings are not failures.
			if (skippedParents.contains(path)) {
				blocked.add(path);
				continue;
			}
			state.markStalePending(name);
			removals.put(path, removal);
			cache.remove(name);
		}
		if (!blocked.isEmpty()) {
			updates.keySet().removeIf(child -> blocked.stream().anyMatch(child::startsWith));
		}
		state.retainStale(eligible);
		for (Map.Entry<Path, String> entry : updates.entrySet()) {
			state.markPending(normalizeRelative(entry.getKey()), entry.getValue());
		}
		state.retainPending(managed);
		state.save(clientPath, logger);
		cache.retainOnly(managed);
		try {
			writeLocalManifest(manifestFile, json);
			cache.save(cacheFile);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not save local manifest or hash cache", e);
		}
		logger.info("V3: " + fromCache + " cached, " + updates.size() + " updates, " + removals.size() + " removals");
		applyChanges(removals, updates, true);
		return true;
	}

	private boolean protectedPath(Path relative, List<String> allow) {
		String name = normalizeRelative(relative);
		return ClientData.isRuntimePath(name) || isOptedOut(name) || matchesAny(allow, relative);
	}

	private String modId(UpdateManifest.File file) {
		String id = file.getModid();
		return id != null && !id.trim().isEmpty() && ClientData.isModJar(file.getPath())
			? id.trim().toLowerCase(Locale.ROOT) : null;
	}

	private static String topLevel(Path relative) {
		return relative.getName(0).toString().toLowerCase(Locale.ROOT);
	}

	private static final String V3_MANIFEST_PATH = "/v3/update.json";
	private static final String LOCAL_MANIFEST = "update.json";
	/** 补丁器副本放 config/SkyCraftUpdater/temp/，固定文件名复用。 */
	private static final String PATCHER_COPY_NAME = "skycraft-updater-patcher.jar";
	/** 同一份旧版本最多尝试删除几轮，超过就放弃（防止一直重启）。 */
	private static final int MAX_STALE_ATTEMPTS = 3;

	/** 玩家手动禁用文件时启动器常用的改名后缀。 */
	private static final String[] DISABLED_SUFFIXES = { ".disabled", ".off" };

	/**
	 * 玩家是否主动放弃了某个文件的管理权：
	 * <ol>
	 *   <li>updater.cfg 的 ignores 命中（支持通配符，也可以只写文件名）——既不下载也不删除；</li>
	 *   <li>目标文件不在，但旁边有 {@code xxx.disabled} / {@code xxx.off}——玩家手动禁用了它。</li>
	 * </ol>
	 */
	private boolean isOptedOut(String relative) {
		String normalized = relative.replace('\\', '/');
		String lower = normalized.toLowerCase(Locale.ROOT);
		for (String suffix : DISABLED_SUFFIXES) {
			if (lower.endsWith(suffix)) {
				return true;
			}
		}
		for (Pattern pattern : ignorePatterns) {
			if (pattern.matcher(matchCase(normalized)).matches()) {
				return true;
			}
		}
		Path target = clientPath.resolve(relative);
		String name = target.getFileName() == null ? null : target.getFileName().toString();
		if (name == null) {
			return false;
		}
		boolean present = Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS);
		for (String suffix : DISABLED_SUFFIXES) {
			if (Files.isRegularFile(target.resolveSibling(name + suffix), LinkOption.NOFOLLOW_LINKS)) {
				if (present) {
					logger.log(Level.WARNING, "Both \"" + relative + "\" and its " + suffix
						+ " copy exist; leaving it alone (delete the .jar if you want it disabled for good)");
				}
				return true;
			}
		}
		return false;
	}

	/**
	 * 把清单里的相对路径解析到游戏目录内；越界（绝对路径、{@code ..}）返回 null。
	 * 清单虽然是可信来源，但没必要让一个坏条目写到游戏目录之外。
	 */
	private Path resolveInClient(String relative) {
		Path base = clientPath.toAbsolutePath().normalize();
		Path target = base.resolve(relative).normalize();
		if (!target.startsWith(base)) {
			logger.log(Level.WARNING, "Ignoring manifest entry outside the game directory: " + relative);
			return null;
		}
		return target;
	}

	/** Resolve existing manifest entries once so case-only paths on Windows can be compared by file identity. */
	private Set<Path> existingManagedPaths(Set<String> manifestPaths) {
		Set<Path> existing = new HashSet<>();
		for (String relative : manifestPaths) {
			Path target = resolveInClient(relative);
			if (target == null || !Files.exists(target)) {
				continue;
			}
			try {
				existing.add(target.toRealPath());
			} catch (IOException e) {
				logger.log(Level.FINE, "Could not resolve managed path " + relative, e);
			}
		}
		return existing;
	}

	private boolean isSameManagedPath(Path candidate, Set<String> manifestPaths, Set<Path> existingManagedPaths) {
		if (manifestPaths.contains(relativePath(candidate))) {
			return true;
		}
		if (!Files.exists(candidate)) {
			return false;
		}
		try {
			Path real = candidate.toRealPath();
			if (existingManagedPaths.contains(real)) {
				return true;
			}
			for (Path managed : existingManagedPaths) {
				if (Files.isSameFile(real, managed)) {
					return true;
				}
			}
		} catch (IOException e) {
			logger.log(Level.FINE, "Could not compare managed path " + candidate, e);
		}
		return false;
	}

	/** 读取上次保存的服务端清单，得到 path → sha256。 */
	private Map<String, String> readManifestHashes(Path file) {
		if (!Files.isRegularFile(file)) {
			return Collections.emptyMap();
		}
		try {
			UpdateManifest local = UpdateManifest.parse(Files.readAllBytes(file));
			Map<String, String> hashes = new HashMap<>();
			for (UpdateManifest.File entry : local.getFiles()) {
				if (!ClientData.isRuntimePath(entry.getPath())) {
					hashes.put(entry.getPath(), entry.getSha256());
				}
			}
			return hashes;
		} catch (IOException | RuntimeException e) {
			logger.log(Level.INFO, "Ignoring unusable local update.json: " + e.getMessage());
			return Collections.emptyMap();
		}
	}

	/** 把服务端清单原样存到本地（内容相同则不重写）。 */
	private void writeLocalManifest(Path file, byte[] json) throws IOException {
		if (Files.isRegularFile(file) && Arrays.equals(Files.readAllBytes(file), json)) {
			return;
		}
		ClientData.writeAtomic(file, json);
	}

	private String relativePath(Path path) {
		Path base = clientPath.toAbsolutePath().normalize();
		Path absolute = path.toAbsolutePath().normalize();
		if (!absolute.startsWith(base)) {
			return path.toString().replace('\\', '/');
		}
		return base.relativize(absolute).toString().replace('\\', '/');
	}

	/** 按文件大小给 mods 下的 jar 建索引，避免为了找重复文件把所有 jar 都哈希一遍。 */
	private Map<Long, List<Path>> indexModJars() throws IOException {
		Map<Long, List<Path>> index = new HashMap<>();
		Path mods = clientPath.resolve("mods");
		if (!Files.isDirectory(mods)) {
			return index;
		}
		try (Stream<Path> stream = Files.walk(mods)) {
			for (Path path : (Iterable<Path>) stream::iterator) {
				if (!Files.isRegularFile(path)) {
					continue;
				}
				if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
					continue;
				}
				long size = Files.size(path);
				List<Path> list = index.get(size);
				if (list == null) {
					list = new ArrayList<>();
					index.put(size, list);
				}
				list.add(path);
			}
		}
		return index;
	}

	/** 在 mods 里找"内容相同但路径不同、且服务端不管理"的文件。 */
	private Path findDuplicate(Map<Long, List<Path>> index, Path target, String sha256,
							   long size, Set<String> manifestPaths, Set<Path> existingManagedPaths) {
		if (size <= 0) {
			return null;
		}
		List<Path> candidates = index.get(size);
		if (candidates == null) {
			return null;
		}
		Path targetAbsolute = target.toAbsolutePath().normalize();
		for (Path candidate : candidates) {
			if (candidate.toAbsolutePath().normalize().equals(targetAbsolute)) {
				continue;
			}
			if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
				|| isSameManagedPath(candidate, manifestPaths, existingManagedPaths)) {
				continue;
			}
			if (sha256.equalsIgnoreCase(sha256(candidate))) {
				return candidate;
			}
		}
		return null;
	}

	/**
	 * 按 modid 给本地 mods 下的 jar 建索引（只在需要判定"旧版本"时才构建）。
	 *
	 * <p>modid 会记进 {@code update-cache.json}：文件大小/mtime 没变就直接复用，
	 * 不必为了一个 mod 的版本判定把 200+ 个 jar 全打开看一遍。</p>
	 */
	private Map<String, List<Path>> indexModIds(LocalCache cache) throws IOException {
		Map<String, List<Path>> index = new HashMap<>();
		Path mods = clientPath.resolve("mods");
		if (!Files.isDirectory(mods)) {
			return index;
		}
		try (Stream<Path> stream = Files.walk(mods)) {
			for (Path path : (Iterable<Path>) stream::iterator) {
				if (!Files.isRegularFile(path)) {
					continue;
				}
				if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")) {
					continue;
				}
				String relative = relativePath(path);
				long size = Files.size(path);
				long modified = Files.getLastModifiedTime(path).toMillis();
				LocalCache.Entry cached = cache.get(relative);
				String modid;
				if (cached != null && cached.getSize() == size && cached.getModified() == modified
					&& cached.getModid() != null) {
					modid = cached.getModid();
				} else {
					modid = ModJarUtils.readModId(path);
					cache.putModid(relative, size, modified, modid);
				}
				if (modid == null) {
					continue;
				}
				String key = modid.toLowerCase(Locale.ROOT);
				List<Path> list = index.get(key);
				if (list == null) {
					list = new ArrayList<>();
					index.put(key, list);
				}
				list.add(path);
			}
		}
		return index;
	}

	private boolean hasProtectedStaleVersion(Map<String, List<Path>> index, String modid, Path target,
											 Set<String> manifestPaths, Set<Path> existingManagedPaths,
											 List<String> allow) {
		List<Path> paths = index.get(modid.toLowerCase(Locale.ROOT));
		if (paths == null) {
			return false;
		}
		Path targetAbsolute = target.toAbsolutePath().normalize();
		for (Path path : paths) {
			if (path.toAbsolutePath().normalize().equals(targetAbsolute)
				|| isSameManagedPath(path, manifestPaths, existingManagedPaths)) {
				continue;
			}
			if (protectedPath(Paths.get(relativePath(path)), allow)) {
				return true;
			}
		}
		return false;
	}

	private boolean isRunningPatcher(Path candidate) {
		if (patcherPath == null || candidate == null) {
			return false;
		}
		Path current = patcherPath.toAbsolutePath().normalize();
		Path target = candidate.toAbsolutePath().normalize();
		if (current.equals(target)) {
			return true;
		}
		try {
			if (Files.exists(current) && Files.exists(target) && Files.isSameFile(current, target)) {
				return true;
			}
		} catch (IOException e) {
			logger.log(Level.FINE, "Could not compare running updater path", e);
		}
		return false;
	}

	private boolean matchesAny(List<String> patterns, Path path) {
		if (patterns.isEmpty()) {
			return false;
		}
		String normalized = path.toString().replace('\\', '/');
		for (String pattern : patterns) {
			if (PathUtils.matchWildcard(matchCase(normalized), matchCase(pattern.replace('\\', '/')))) {
				return true;
			}
		}
		return false;
	}

	private static String matchCase(String path) {
		return File.separatorChar == '\\' ? path.toLowerCase(Locale.ROOT) : path;
	}

	private static String normalizeRelative(Path path) {
		return path.toString().replace('\\', '/');
	}

	/** 小写 sha256；文件不存在或读取失败返回 null。 */
	private String sha256(Path path) {
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
			return null;
		}
		try {
			return ClientData.sha256(path);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not hash " + path, e);
			return null;
		}
	}

	private String describeServer() {
		return address.getHostString() + ":" + address.getPort();
	}

	private byte[] httpGet(String pathAndQuery, int connectMillis, int readMillis) throws IOException {
		HttpURLConnection http = null;
		try {
			URL url = new URL(useHttps ? "https" : "http", address.getHostString(), address.getPort(), pathAndQuery);
			http = (HttpURLConnection) url.openConnection();
			http.setConnectTimeout(connectMillis);
			http.setReadTimeout(readMillis);
			http.setRequestMethod("GET");
			UpdateAuth.apply(http, authKey);
			int code = http.getResponseCode();
			if (code == HttpURLConnection.HTTP_NOT_FOUND) {
				return null;
			}
			if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
				throw new IOException("Update server rejected the configured authKey (HTTP 401)");
			}
			if (code != HttpURLConnection.HTTP_OK) {
				throw new IOException("Unexpected response code " + code + " for " + pathAndQuery);
			}
			try (InputStream in = http.getInputStream()) {
				ByteArrayOutputStream out = new ByteArrayOutputStream();
				byte[] buffer = new byte[8192];
				int len;
				while ((len = in.read(buffer)) >= 0) {
					out.write(buffer, 0, len);
				}
				return out.toByteArray();
			}
		} finally {
			if (http != null) {
				http.disconnect();
			}
		}
	}

	private Map<String, ProtocolHandler.ManifestEntry> downloadManifest() {
		logger.log(Level.INFO, "Downloading manifest...");

		try {
			URLConnection connection = new URL(useHttps ? "https" : "http", address.getHostString(), address.getPort(), Protocol.CURRENT_PROTOCOL.getHandler().getProtocolURL("manifest")).openConnection();
			if (!(connection instanceof HttpURLConnection)) {
				logger.log(Level.WARNING, "Could not contact update server " + describeServer());
				return Collections.emptyMap();
			}
			HttpURLConnection http = (HttpURLConnection) connection;
			try {
				http.setConnectTimeout(3000);
				http.setReadTimeout(10000);
				http.setRequestMethod("GET");
				UpdateAuth.apply(http, authKey);
				http.connect();
				if (http.getResponseCode() != 200) {
					logger.log(Level.WARNING, "Could not contact update server " + describeServer()
						+ ", response code = " + http.getResponseCode());
					return Collections.emptyMap();
				}
				try (JsonReader json = new JsonReader(new InputStreamReader(http.getInputStream(), StandardCharsets.UTF_8))) {
					return parseManifest(json);
				} catch (IllegalStateException e) {
					logger.log(Level.WARNING, "Illegal hashes format", e);
					return Collections.emptyMap();
				}
			} finally {
				http.disconnect();
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not download manifest", e);
			return Collections.emptyMap();
		}
	}

	private Map<String, ProtocolHandler.ManifestEntry> parseManifest(JsonReader json) throws IOException {
		Map<String, ProtocolHandler.ManifestEntry> entryMap = new HashMap<>();
		json.beginArray();
		while (json.hasNext()) {
			json.beginObject();
			String category = null;
			Path path = null;
			List<String> ignoreClient = new ArrayList<>();
			while (json.hasNext()) {
				switch (json.nextName()) {
				case "category":
					category = json.nextString();
					break;
				case "path":
					try {
						path = Paths.get(json.nextString()).normalize();
						if (path.getRoot() != null || path.startsWith("..")) {
							return Collections.emptyMap();
						}
					} catch (InvalidPathException e) {
						logger.log(Level.WARNING, "Illegal hashes format", e);
						return Collections.emptyMap();
					}
					break;
				case "ignore-client":
					json.beginArray();
					while (json.hasNext()) {
						String ignore = json.nextString();
						ignoreClient.add(ignore);
					}
					json.endArray();
					break;
				default:
					json.skipValue();
				}
			}
			if (category == null || path == null) {
				logger.log(Level.WARNING, "Illegal hashes format");
				return Collections.emptyMap();
			}
			ProtocolHandler.ManifestEntry entry = new ProtocolHandler.ManifestEntry(category, path, new ArrayList<>(), ignoreClient);
			entryMap.put(category, entry);
			json.endObject();
		}
		json.endArray();
		return entryMap;
	}

	private Optional<Map<Path, String>> downloadHashes(String category, ProtocolHandler.ManifestEntry entry) {
		logger.log(Level.INFO, "Downloading category \"" + category + "\" hashes...");

		try {
			URLConnection connection = new URL(useHttps ? "https" : "http", address.getHostString(), address.getPort(), Protocol.CURRENT_PROTOCOL.getHandler().getProtocolURL("hashes") + "?category=" + URLEncoder.encode(category, "UTF-8")).openConnection();
			if (!(connection instanceof HttpURLConnection)) {
				logger.log(Level.WARNING, "Could not contact update server");
				return Optional.empty();
			}
			HttpURLConnection http = (HttpURLConnection) connection;
			try {
				http.setConnectTimeout(3000);
				http.setReadTimeout(10000);
				http.setRequestMethod("GET");
				UpdateAuth.apply(http, authKey);
				http.connect();
				if (http.getResponseCode() != 200) {
					logger.log(Level.WARNING, "Could not contact update server, response code = " + http.getResponseCode());
					return Optional.empty();
				}
				try (JsonReader json = new JsonReader(new InputStreamReader(http.getInputStream(), StandardCharsets.UTF_8))) {
					return parseHashes(json, entry);
				} catch (IllegalStateException e) {
					logger.log(Level.WARNING, "Illegal hashes format", e);
					return Optional.empty();
				}
			} finally {
				http.disconnect();
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not download category \"" + category + "\" hashes", e);
			return Optional.empty();
		}
	}

	private Optional<Map<Path, String>> parseHashes(JsonReader json, ProtocolHandler.ManifestEntry entry) throws IOException {
		Map<Path, String> hashes = new HashMap<>();
		json.beginArray();
		while (json.hasNext()) {
			json.beginObject();
			Path path = null;
			String hash = null;
			boolean ignored = false;
			while (json.hasNext()) {
				switch (json.nextName()) {
				case "path":
					try {
						String categoryRelative = json.nextString().replace('\\', '/');
						if (ClientData.isRuntimePath(entry.getPath().resolve(categoryRelative).toString())
							|| entry.getIgnoreClient().stream().anyMatch(ignore ->
								PathUtils.matchWildcard(categoryRelative, ignore.replace('\\', '/')))) {
							ignored = true;
						} else {
							path = entry.getPath().resolve(Paths.get(categoryRelative)).normalize();
						}
					} catch (InvalidPathException e) {
						logger.log(Level.WARNING, "Illegal hashes format", e);
						return Optional.empty();
					}
					break;
				case "hash":
					hash = json.nextString();
					break;
				default:
					json.skipValue();
				}
			}
			if (ignored) {
				json.endObject();
				continue;
			}
			if (path == null || hash == null || !hash.matches("[0-9a-fA-F]{32}")
				|| path.getRoot() != null || path.normalize().startsWith("..") || hashes.containsKey(path)) {
				logger.log(Level.WARNING, "Illegal hashes format");
				return Optional.empty();
			}
			hashes.put(path, hash);
			json.endObject();
		}
		json.endArray();
		return Optional.of(hashes);
	}

	private Optional<Map<Path, String>> calcHashes(String category, ProtocolHandler.ManifestEntry entry) {
		logger.log(Level.INFO, "Calculating category \"" + category + "\" file hashes...");

		Map<Path, String> hashes = new HashMap<>();
		try {
			Path categoryRoot = clientPath.resolve(entry.getPath());
			if (Files.isDirectory(categoryRoot)) {
				try (Stream<Path> paths = Files.walk(categoryRoot)) {
					for (Path path : (Iterable<Path>) paths::iterator) {
						if (!Files.isRegularFile(path)) continue;
						String relativePath = categoryRoot.relativize(path).toString().replace('\\', '/');
						String gameRelative = entry.getPath().resolve(relativePath).toString().replace('\\', '/');
						if (ClientData.isRuntimePath(gameRelative) || isOptedOut(gameRelative)
							|| entry.getIgnoreClient().stream().anyMatch(ignore ->
								PathUtils.matchWildcard(relativePath, ignore.replace('\\', '/')))) continue;
						String hash;
						try {
							hash = ClientData.md5(path);
						} catch (IOException e) {
							logger.log(Level.WARNING, "Could not calculate file hash", e);
							continue;
						}
						// key 保持"相对游戏目录"的形式，交给 Patcher 时它再拼上根目录
						hashes.put(Paths.get(gameRelative), hash);
					}
				}
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Error occurred while calculating category \"" + category + "\" file hashes", e);
			return Optional.empty();
		}
		return Optional.of(hashes);
	}

	private void updateFiles(Map<Path, String> serverHashes, Map<Path, String> clientHashes) {
		Map<Path, String> updates = new LinkedHashMap<>();
		boolean incomplete = false;
		for (Map.Entry<Path, String> file : serverHashes.entrySet()) {
			Path path = file.getKey();
			if (file.getValue().equalsIgnoreCase(clientHashes.get(path))) {
				continue;
			}
			if (isOptedOut(normalizeRelative(path)) || state.isIgnored(path.toString(), file.getValue())) {
				// No mod IDs in v2. An unavailable replacement makes unrelated-looking
				// removals ambiguous, including on the launch after retry exhaustion.
				incomplete = true;
				continue;
			}
			updates.put(path, file.getValue());
		}
		Map<Path, Removal> removals = new LinkedHashMap<>();
		for (Map.Entry<Path, String> file : clientHashes.entrySet()) {
			Path path = file.getKey();
			String name = normalizeRelative(path);
			if (serverHashes.containsKey(path) || isOptedOut(name)
				|| state.staleAttempts(name) >= MAX_STALE_ATTEMPTS) {
				continue;
			}
			Path absolute = resolveInClient(name);
			if (absolute == null || !Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			if (isRunningPatcher(absolute)) {
				Removal replacement = legacySelfReplacement(serverHashes, clientHashes, updates.keySet());
				if (replacement != null) {
					removals.put(path, replacement);
				}
			} else if (!incomplete) {
				removals.put(path, Removal.independent(file.getValue()));
			}
		}
		for (Map.Entry<Path, String> file : updates.entrySet()) {
			state.markPending(file.getKey().toString(), file.getValue());
		}
		for (Path path : removals.keySet()) {
			state.markStalePending(path.toString());
		}
		state.save(clientPath, logger);
		applyChanges(removals, updates, false);
	}

	private Removal legacySelfReplacement(Map<Path, String> server, Map<Path, String> local, Set<Path> updates) {
		if (selfModId == null) {
			return null;
		}
		boolean downloadingJar = false;
		for (Map.Entry<Path, String> file : server.entrySet()) {
			Path path = file.getKey();
			Path absolute = clientPath.resolve(path);
			if (!ClientData.isModJar(normalizeRelative(path)) || isRunningPatcher(absolute)) {
				continue;
			}
			if (updates.contains(path)) {
				downloadingJar = true;
			} else if (file.getValue().equalsIgnoreCase(local.get(path))
				&& selfModId.equalsIgnoreCase(ModJarUtils.readModId(absolute))) {
				return Removal.replacedBy(path, selfModId);
			}
		}
		// Look only at verified, successfully installed JARs in the patcher.
		return downloadingJar ? new Removal("", "", selfModId) : null;
	}

	private static final class Removal {
		final String hash;
		final String replacement;
		final String modId;

		Removal(String hash, String replacement, String modId) {
			this.hash = hash;
			this.replacement = replacement;
			this.modId = modId;
		}

		static Removal independent(String hash) {
			return new Removal(hash, "", "");
		}

		static Removal replacedBy(Path replacement, String modId) {
			return new Removal("", normalizeRelative(replacement), modId);
		}
	}

	/** Protocol 1 carries an expected replacement path and modid for each removal, including legacy self-updates. */
	private void applyChanges(Map<Path, Removal> filesToRemove, Map<Path, String> filesToUpdate, boolean contentAddressed) {
		if (filesToRemove.isEmpty() && filesToUpdate.isEmpty()) {
			logger.log(Level.INFO, "No updates found");
			return;
		}

		if (patcherPath == null || !Files.isRegularFile(patcherPath)) {
			logger.log(Level.WARNING, "Could not find patcher jar, skipping update");
			return;
		}

		logger.log(Level.INFO, "Starting patcher process ...");

		Path patcherCopy;
		try {
			// 复用游戏目录下 temp/ 里的同一份副本，避免每次更新往系统临时目录丢一个 3.8 MB 的 jar
			patcherCopy = ClientData.tempDir(clientPath).resolve(PATCHER_COPY_NAME);
			Path tempDir = patcherCopy.getParent();
			if (tempDir != null) {
				Files.createDirectories(tempDir);
			}
			Files.copy(patcherPath, patcherCopy, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not copy patcher", e);
			return;
		}

		try {
			String javaHome = System.getProperty("java.home");
			String javaBin = javaHome + File.separator + "bin" + File.separator + "java";
			Process process = Runtime.getRuntime().exec(new String[] { javaBin, "-cp" , patcherCopy.toAbsolutePath().toString(), Patcher.class.getName() });
			try (DataOutputStream stream = new DataOutputStream(process.getOutputStream())) {
				stream.writeInt(Patcher.PROTOCOL_VERSION);
				stream.writeUTF(address.getHostString());
				stream.writeInt(address.getPort());
				stream.writeUTF(clientPath.toAbsolutePath().toString());
				stream.writeUTF(authKey);
				stream.writeBoolean(useHttps);
				stream.writeBoolean(contentAddressed);
				stream.writeInt(filesToRemove.size());
				for (Map.Entry<Path, Removal> entry : filesToRemove.entrySet()) {
					stream.writeUTF(entry.getKey().toString());
					stream.writeUTF(entry.getValue().hash);
					stream.writeUTF(entry.getValue().replacement);
					stream.writeUTF(entry.getValue().modId);
				}
				stream.writeInt(filesToUpdate.size());
				for (Map.Entry<Path, String> entry : filesToUpdate.entrySet()) {
					stream.writeUTF(entry.getKey().toString());
					stream.writeUTF(entry.getValue());
				}
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not start patcher process", e);
			return;
		}
		exitJava.run();
	}
}
