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
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;
import java.nio.file.AtomicMoveNotSupportedException;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.LocalCache;
import org.skycraft.updater.core.data.UpdateState;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import org.apache.commons.codec.digest.DigestUtils;
import org.skycraft.updater.core.data.ManifestEntry;
import org.skycraft.updater.core.data.UpdateFile;
import org.skycraft.updater.core.data.UpdateManifest;
import org.skycraft.updater.utils.ModJarUtils;
import org.skycraft.updater.utils.PathUtils;

public final class Updater implements Runnable {
	private final Logger logger;
	private final InetSocketAddress address;
	private final Path patcherPath;
	private final Path clientPath;
	private final List<String> ignores;
	private final List<Pattern> ignorePatterns = new ArrayList<>();
	private final Runnable exitJava;
	private final String authKey;
	private final boolean useHttps;
	/** 更新器自己的 modid，小写；用于清理自我更新留下的旧 jar。 */
	private final String selfModId;
	private UpdateState state;

	public Updater(Logger logger, InetSocketAddress address, Path patcherPath, Path clientPath, List<String> ignores, Runnable exitJava) {
		this(logger, address, patcherPath, clientPath, ignores, exitJava, null, "");
	}

	/**
	 * @param selfModId 更新器自己的 modid（如 {@code "updater"}）。非空时即使服务端不再分发它，
	 *                  也会清理 mods 下同 modid 的其它 jar —— 自我更新最容易留下这种残留。
	 */
	public Updater(Logger logger, InetSocketAddress address, Path patcherPath, Path clientPath, List<String> ignores,
				   Runnable exitJava, String selfModId) {
		this(logger, address, patcherPath, clientPath, ignores, exitJava, selfModId, "");
	}

	public Updater(Logger logger, InetSocketAddress address, Path patcherPath, Path clientPath, List<String> ignores,
				   Runnable exitJava, String selfModId, String authKey) {
		this(logger, address, patcherPath, clientPath, ignores, exitJava, selfModId, authKey, false);
	}

	public Updater(Logger logger, InetSocketAddress address, Path patcherPath, Path clientPath, List<String> ignores,
				   Runnable exitJava, String selfModId, String authKey, boolean useHttps) {
		this.logger = logger;
		this.address = address;
		this.patcherPath = patcherPath;
		this.clientPath = clientPath;
		this.ignores = ignores;
		this.exitJava = exitJava;
		this.authKey = UpdateAuth.normalize(authKey);
		this.useHttps = useHttps;
		this.selfModId = selfModId == null || selfModId.trim().isEmpty() ? null : selfModId.trim().toLowerCase();
		for (String pattern : ignores) {
			// 通配符不能走 Paths.get（Windows 上 '*' 是非法字符会直接抛异常），这里只做正则预编译
			String text = pattern == null ? "" : pattern.trim().replace('\\', '/');
			if (!text.isEmpty()) {
				ignorePatterns.add(PathUtils.compileWildcard(text));
			}
		}
	}

	@Override
	public void run() {
		state = UpdateState.load(clientPath, logger);
		state.reconcile(clientPath, UpdateState.readApplied(clientPath, logger), logger);
		state.pruneStale(clientPath);
		state.save(clientPath, logger);
		if (state.getIgnoredCount() > 0) {
			logger.log(Level.INFO, "Not managing " + state.getIgnoredCount()
				+ " file(s) that are rewritten locally on every launch (see " + UpdateState.FILE_NAME + ")");
		}
		if (patcherPath != null && state.getIgnoredPaths().contains(relativePath(patcherPath))) {
			// 更新器自己的 jar 被"停止管理"后，无论服务端换多少版都不会再更新 —— 必须说清楚
			logger.log(Level.WARNING, "Self-update is suspended: \"" + relativePath(patcherPath)
				+ "\" was overwritten after the updater replaced it, so it is no longer managed."
				+ " Put the jar back into place manually, or delete " + ClientData.dir(clientPath).resolve(UpdateState.FILE_NAME)
				+ " to let the updater manage itself again.");
		}
		try {
			if (runManifestUpdate()) {
				return;
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Manifest update failed, falling back to legacy protocol", e);
		}
		logger.log(Level.INFO, "Falling back to legacy directory-mirror protocol");
		Map<String, ManifestEntry> legacyManifest = downloadManifest();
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

	/**	 * 清单式更新（v3）：
	 * <ol>
	 *   <li>拉取服务端的 update.json，并在游戏目录存一份（下次启动用它判断"服务端这条变没变"）</li>
	 *   <li>逐条比对本地文件哈希：服务端没变 + 本地大小/mtime 没变 → 直接跳过，不读盘算哈希</li>
	 *   <li>mods 下的 jar 若本地已有同内容文件，直接重命名过去：省一次下载，也不会留下两个内容相同的 mod</li>
	 * </ol>
	 *
	 * @return true 表示服务端提供了可用的 update.json 并已处理完毕（无论有无变更）；
	 *         false 表示服务端没有该文件或格式不合法，调用方应回退到旧协议。
	 */
	private boolean runManifestUpdate() throws IOException {
		logger.log(Level.INFO, "Downloading update.json ...");
		byte[] json;
		try {
			json = httpGet(V3_MANIFEST_PATH, 3000, 10000);
		} catch (IOException e) {
			// 请求失败时不要再走旧协议：若是鉴权失败，回退也会失败且只会拉长启动时间
			logger.log(Level.WARNING, "Could not fetch the update manifest from " + describeServer()
				+ "; skipping update for this launch", e);
			return true;
		}
		if (json == null) {
			logger.log(Level.INFO, "Server " + describeServer() + " does not provide update.json, using legacy protocol");
			return false;
		}

		UpdateManifest manifest;
		try {
			manifest = UpdateManifest.parse(json);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Invalid update.json, using legacy protocol", e);
			return false;
		}

		Path manifestFile = ClientData.dir(clientPath).resolve(LOCAL_MANIFEST);
		Path cacheFile = ClientData.dir(clientPath).resolve(LocalCache.FILE_NAME);
		Map<String, String> previous = readManifestHashes(manifestFile);
		LocalCache cache = LocalCache.load(cacheFile);
		Map<Path, String> filesToUpdate = new HashMap<>();
		Map<String, Path> materialized = new HashMap<>();
		Set<String> manifestPaths = new HashSet<>();

		Map<Long, List<Path>> modJarIndex = null;
		Map<String, List<Path>> modIdIndex = null;
		int unchanged = 0;
		int fromCache = 0;
		int renamed = 0;
		int serverDuplicates = 0;
		int removedStale = 0;
		int ignoredByState = 0;
		int optedOut = 0;
		// 进程内删不掉（被当前 JVM 占用，典型是更新器自己）的旧版本，交给补丁进程在游戏退出后删
		Map<Path, String> pendingDeletes = new LinkedHashMap<>();

		for (UpdateFile file : manifest.getFiles()) {
			String relative = file.getPath();
			String expected = file.getSha256();
			manifestPaths.add(relative);
			Path targetRel;
			Path target;
			try {
				targetRel = Paths.get(relative);
				target = resolveInClient(relative);
			} catch (InvalidPathException e) {
				logger.log(Level.WARNING, "Ignoring illegal path in update.json: " + relative);
				continue;
			}
			if (target == null) {
				continue;
			}

			if (state.isIgnored(relative, expected)) {
				ignoredByState++;
				continue;
			}
			if (isOptedOut(relative)) {
				optedOut++;
				logger.log(Level.INFO, "Client opted out of \"" + relative + "\", leaving it alone");
				continue;
			}

			boolean exists = Files.isRegularFile(target);
			long size = exists ? Files.size(target) : -1L;
			long modified = exists ? Files.getLastModifiedTime(target).toMillis() : -1L;

			LocalCache.Entry cached = cache.get(relative);
			boolean serverUnchanged = expected.equalsIgnoreCase(previous.get(relative));
			boolean localUntouched = cached != null && exists
				&& cached.getSize() == size && cached.getModified() == modified
				&& expected.equalsIgnoreCase(cached.getSha256());

			String localHash;
			if (serverUnchanged && localUntouched) {
				localHash = expected;
				fromCache++;
			} else {
				localHash = sha256(target);
			}

			if (expected.equalsIgnoreCase(localHash)) {
				unchanged++;
				if (exists) {
					cache.put(relative, size, modified, localHash);
				}
				materialized.put(expected, target);
				continue;
			}

			if (isManagedModJar(relative)) {
				Path already = materialized.get(expected);
				if (already != null) {
					serverDuplicates++;
					logger.log(Level.WARNING, "Server lists two files with identical content: \""
						+ relative + "\" and \"" + already + "\"; keeping a single copy");
					continue;
				}
				if (modJarIndex == null) {
					modJarIndex = indexModJars();
				}
				Path duplicate = findDuplicate(modJarIndex, target, expected, file.getSize(), manifestPaths);
				if (duplicate != null) {
					try {
						Path parent = target.toAbsolutePath().getParent();
						if (parent != null) {
							Files.createDirectories(parent);
						}
						Files.move(duplicate, target);
						String movedFrom = relativePath(duplicate);
						cache.remove(movedFrom);
						cache.put(relative, Files.size(target), Files.getLastModifiedTime(target).toMillis(), expected);
						materialized.put(expected, target);
						renamed++;
						logger.log(Level.INFO, "Local duplicate \"" + movedFrom + "\" renamed to \""
							+ relative + "\" (same content, download skipped)");
						continue;
					} catch (IOException e) {
						logger.log(Level.WARNING, "Could not rename \"" + relativePath(duplicate)
							+ "\" to \"" + relative + "\", downloading instead", e);
					}
				}
			}

			if (isManagedModJar(relative) && file.getModid() != null) {
				if (modIdIndex == null) {
					modIdIndex = indexModIds(cache);
				}
				removedStale += removeStaleVersions(modIdIndex, file.getModid(), target, relative, manifestPaths, cache, pendingDeletes);
			}

			logger.log(Level.INFO, "Found file \"" + relative + "\" to update");
			// 不删缓存条目：只更新哈希时 Size/mtime 一变，localUntouched 自然失效；保留 modid 供下次复用
			filesToUpdate.put(targetRel, expected);
		}

		// 主循环只处理清单里的文件；这里补一次全局清扫，覆盖"同 modid 的旧版本残留、
		// 而清单里那一版客户端早就已经是最新"的情况（主循环不会进更新分支）。
		Set<String> manifestModIds = new HashSet<>();
		for (UpdateFile file : manifest.getFiles()) {
			if (file.getModid() != null) {
				manifestModIds.add(file.getModid().toLowerCase());
			}
		}
		if (selfModId != null) {
			// 服务端可能不再分发更新器本身，但自我更新留下的旧 jar 仍然必须清掉
			manifestModIds.add(selfModId);
		}
		removedStale += sweepStaleMods(manifestModIds, manifestPaths, cache, pendingDeletes);

		logger.log(Level.INFO, "Up to date: " + unchanged + " (of which from cache: " + fromCache + ")"
			+ ", to update: " + filesToUpdate.size()
			+ (renamed > 0 ? ", renamed local duplicates: " + renamed : "")
			+ (removedStale > 0 ? ", removed stale versions: " + removedStale : "")
			+ (serverDuplicates > 0 ? ", server duplicates ignored: " + serverDuplicates : "")
			+ (ignoredByState > 0 ? ", skipped (rewritten locally): " + ignoredByState : "")
			+ (optedOut > 0 ? ", opted out by client: " + optedOut : ""));

		cache.retainOnly(manifestPaths);
		try {
			writeLocalManifest(manifestFile, json);
			cache.save(cacheFile);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not save local update.json / update-cache.json", e);
		}
		for (Map.Entry<Path, String> entry : filesToUpdate.entrySet()) {
			state.markPending(entry.getKey().toString(), entry.getValue());
		}
		state.retainPending(manifestPaths);
		// 本轮已经删掉的旧版本，把它的失败计数清掉
		state.pruneStale(clientPath);
		state.save(clientPath, logger);

		Map<Path, String> filesToRemove = new HashMap<>();
		int queuedStale = 0;

		// 把「进程内删不掉」的旧版本交给补丁进程；连续多轮删不掉就放弃，避免反复重启
		for (Map.Entry<Path, String> entry : pendingDeletes.entrySet()) {
			String relative = entry.getKey().toString().replace('\\', '/');
			if (!Files.exists(clientPath.resolve(relative))) {
				state.clearStale(relative);
				continue;
			}
			if (state.staleAttempts(relative) >= MAX_STALE_ATTEMPTS) {
				logger.log(Level.WARNING, "Giving up on stale \"" + relative
					+ "\": it is still locked after " + MAX_STALE_ATTEMPTS
					+ " attempt(s). Delete it manually and restart the game.");
				state.clearStale(relative);
				continue;
			}
			state.markStalePending(relative);
			logger.log(Level.INFO, "Found file \"" + relative + "\" to remove (stale version, queued for the patcher)");
			filesToRemove.put(entry.getKey(), "");
			queuedStale++;
		}
		if (queuedStale > 0) {
			// stale 计数必须落盘，否则下一轮又从 0 开始，会无限重启
			state.save(clientPath, logger);
		}

		// 上一轮清单里有、这次没有的：服务端不再管理这个文件 → 删除本地副本
		// （只针对"我们曾经下发过"的文件，玩家自己加的东西从来没进过本地清单，不会被误删）
		// 但如果它所在的顶层目录这次整块都不在清单里（例如服务端把 include 从 shaderpacks/** 收窄到 mods/**），
		// 那只是"不再管理"，不是"下架"，一律保留并告警，避免静默删掉玩家的光影/材质。
		Set<String> managedTops = new HashSet<>();
		for (String path : manifestPaths) {
			int slash = path.indexOf('/');
			managedTops.add(slash < 0 ? path : path.substring(0, slash).toLowerCase());
		}
		int vanished = 0;
		for (String old : previous.keySet()) {
			if (manifestPaths.contains(old)) {
				continue;
			}
			int slash = old.indexOf('/');
			String top = (slash < 0 ? old : old.substring(0, slash)).toLowerCase();
			if (!managedTops.contains(top)) {
				logger.log(Level.INFO, "Keeping \"" + old + "\": the server no longer manages \"" + top
					+ "\" at all (rules changed), it was not removed from the manifest as an item");
				continue;
			}
			Path oldPath;
			try {
				oldPath = Paths.get(old);
			} catch (InvalidPathException e) {
				continue;
			}
			Path absentAbsolute = resolveInClient(old);
			if (absentAbsolute == null) {
				continue;
			}
			if (patcherPath != null
				&& absentAbsolute.toAbsolutePath().normalize().equals(patcherPath.toAbsolutePath().normalize())) {
				// 正在运行的就是它自己，删不掉也不该删：服务端要下架更新器请手动处理
				logger.log(Level.WARNING, "The server manifest no longer lists \"" + old
					+ "\" but that is the updater currently running, leaving it in place");
				continue;
			}
			if (matchesAny(manifest.getAllow(), oldPath)) {
				logger.log(Level.WARNING, "Refusing to delete \"" + old + "\" because it matches policy.allow");
				continue;
			}
			if (isOptedOut(old)) {
				optedOut++;
				logger.log(Level.INFO, "Client opted out of \"" + old + "\", not deleting it");
				continue;
			}
			if (!Files.exists(absentAbsolute)) {
				cache.remove(old);
				continue;
			}
			logger.log(Level.INFO, "Found file \"" + old + "\" to remove (no longer in the server manifest)");
			filesToRemove.put(oldPath, "");
			cache.remove(old);
			vanished++;
		}
		if (vanished > 0) {
			logger.log(Level.WARNING, "The server manifest no longer lists " + vanished
				+ " file(s) that it used to manage; they will be deleted from the client"
				+ " (see the \"no longer in the server manifest\" lines above)");
		}

		for (String raw : manifest.getDelete()) {
			Path path;
			try {
				path = Paths.get(raw);
			} catch (InvalidPathException e) {
				logger.log(Level.WARNING, "Illegal path in policy.delete: " + raw);
				continue;
			}
			Path absolute = resolveInClient(raw);
			if (absolute == null) {
				continue;
			}
			if (matchesAny(manifest.getAllow(), path)) {
				logger.log(Level.WARNING, "Refusing to delete " + path + " because it matches policy.allow");
				continue;
			}
			if (isOptedOut(raw)) {
				logger.log(Level.INFO, "Client opted out of \"" + raw + "\", not deleting it");
				continue;
			}
			if (!Files.exists(absolute)) {
				continue;
			}
			logger.log(Level.INFO, "Found file \"" + path + "\" to remove (policy.delete)");
			filesToRemove.put(path, "");
		}

		applyChanges(filesToRemove, filesToUpdate, true);
		return true;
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
		for (Pattern pattern : ignorePatterns) {
			if (pattern.matcher(normalized).matches()) {
				return true;
			}
		}
		Path target = clientPath.resolve(relative);
		String name = target.getFileName() == null ? null : target.getFileName().toString();
		if (name == null) {
			return false;
		}
		boolean present = Files.isRegularFile(target);
		for (String suffix : DISABLED_SUFFIXES) {
			if (Files.isRegularFile(target.resolveSibling(name + suffix))) {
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

	/** 读取上次保存的服务端清单，得到 path → sha256。 */
	private Map<String, String> readManifestHashes(Path file) {
		if (!Files.isRegularFile(file)) {
			return Collections.emptyMap();
		}
		try {
			UpdateManifest local = UpdateManifest.parse(Files.readAllBytes(file));
			Map<String, String> hashes = new HashMap<>();
			for (UpdateFile entry : local.getFiles()) {
				hashes.put(entry.getPath(), entry.getSha256());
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
		Path parent = file.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
		Files.write(tmp, json);
		try {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	/** 只有 mods 下的 jar 才会因为"内容相同"造成重复 mod，其它目录一概不做去重。 */
	private boolean isManagedModJar(String relative) {
		String lower = relative.replace('\\', '/').toLowerCase();
		return lower.startsWith("mods/") && lower.endsWith(".jar");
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
				if (!path.getFileName().toString().toLowerCase().endsWith(".jar")) {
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
							   long size, Set<String> manifestPaths) {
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
			if (manifestPaths.contains(relativePath(candidate))) {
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
				if (!path.getFileName().toString().toLowerCase().endsWith(".jar")) {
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
				String key = modid.toLowerCase();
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

	/**
	 * 删除本地"同一个 mod 的其它版本"。
	 *
	 * <p>例：服务端要 angelica-2.2.45.jar，本地还留着 angelica-2.2.43.jar，
	 * 两者 modid 相同 —— 不处理的话新文件下载后 Forge 会因为重复 modid 崩溃。
	 * 旧版本在服务端清单里也出现的（服主故意要求并存）则不动。</p>
	 *
	 * <p>删不掉的（Windows 上正在被 JVM 占用的 jar，典型就是更新器自己）先记进
	 * {@code pendingDeletes}，交给补丁进程在游戏退出后删。</p>
	 */
	private int removeStaleVersions(Map<String, List<Path>> index, String modid, Path target,
									String relative, Set<String> manifestPaths, LocalCache cache,
									Map<Path, String> pendingDeletes) {
		List<Path> paths = index.get(modid.toLowerCase());
		if (paths == null) {
			return 0;
		}
		Path targetAbsolute = target.toAbsolutePath().normalize();
		Path selfAbsolute = patcherPath == null ? null : patcherPath.toAbsolutePath().normalize();
		int removed = 0;
		for (Path path : new ArrayList<>(paths)) {
			if (path.toAbsolutePath().normalize().equals(targetAbsolute)) {
				continue;
			}
			String otherRelative = relativePath(path);
			if (manifestPaths.contains(otherRelative)) {
				// 服务端清单里也有它，属于正常并存，不动
				continue;
			}
			if (selfAbsolute != null && path.toAbsolutePath().normalize().equals(selfAbsolute)) {
				// 正在运行的就是它本身：这一轮还得靠它启动补丁进程（applyChanges 会把 jar 复制到
				// temp/ 再执行），现在删掉就会直接失败。交给补丁进程在游戏退出后删。
				logger.log(Level.INFO, "Queued stale version \"" + otherRelative
					+ "\" (the running updater) for removal after the game exits");
				pendingDeletes.put(Paths.get(otherRelative), "");
				cache.remove(otherRelative);
				paths.remove(path);
				continue;
			}
			try {
				Files.deleteIfExists(path);
				cache.remove(otherRelative);
				paths.remove(path);
				removed++;
				logger.log(Level.INFO, "Removed stale version \"" + otherRelative + "\" (same modid \""
					+ modid + "\" as \"" + relative + "\")");
			} catch (IOException e) {
				logger.log(Level.WARNING, "Could not remove stale version \"" + otherRelative
					+ "\" (in use), will delete it after the game exits", e);
				pendingDeletes.put(Paths.get(otherRelative), "");
				cache.remove(otherRelative);
				paths.remove(path);
			}
		}
		return removed;
	}

	private boolean matchesAny(List<String> patterns, Path path) {
		if (patterns.isEmpty()) {
			return false;
		}
		String normalized = path.toString().replace('\\', '/');
		for (String pattern : patterns) {
			if (PathUtils.matchWildcard(normalized, pattern.replace('\\', '/'))) {
				return true;
			}
		}
		return false;
	}

	/**
	 * 清单里一个 mod 只留一个版本：本地多出来的、modid 与服务端清单相同的 jar 一律删除。
	 *
	 * <p>覆盖"服务端换了版本，但客户端那个文件早就是最新的"这种情况 —— 此时主循环不会
	 * 进入更新分支，{@link #removeStaleVersions} 也就不会跑，残留旧版会和它撞 modid。
	 * 清单里没有的 mod（玩家自己加的）不动。</p>
	 */
	private int sweepStaleMods(Set<String> manifestModIds, Set<String> manifestPaths, LocalCache cache,
							   Map<Path, String> pendingDeletes) throws IOException {
		if (manifestModIds.isEmpty()) {
			return 0;
		}
		Path mods = clientPath.resolve("mods");
		if (!Files.isDirectory(mods)) {
			return 0;
		}
		int removed = 0;
		Path selfJar = patcherPath == null ? null : patcherPath.toAbsolutePath().normalize();
		try (Stream<Path> stream = Files.walk(mods)) {
			for (Path path : (Iterable<Path>) stream::iterator) {
				if (!Files.isRegularFile(path)) {
					continue;
				}
				if (!path.getFileName().toString().toLowerCase().endsWith(".jar")) {
					continue;
				}
				if (selfJar != null && path.toAbsolutePath().normalize().equals(selfJar)) {
					// 正在运行的更新器自己，绝不能删
					continue;
				}
				String relative = relativePath(path);
				if (manifestPaths.contains(relative) || isOptedOut(relative)) {
					continue;
				}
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
				if (modid == null || !manifestModIds.contains(modid.toLowerCase())) {
					continue;
				}
				try {
					Files.deleteIfExists(path);
					cache.remove(relative);
					removed++;
					logger.log(Level.INFO, "Removed stale version \"" + relative
						+ "\" (server ships a different version of modid \"" + modid + "\")");
				} catch (IOException e) {
					logger.log(Level.WARNING, "Could not remove stale version \"" + relative
						+ "\" (in use), will delete it after the game exits", e);
					pendingDeletes.put(Paths.get(relative), "");
					cache.remove(relative);
				}
			}
		}
		return removed;
	}

	/** 小写 sha256；文件不存在或读取失败返回 null。 */
	private String sha256(Path path) {
		if (!Files.isRegularFile(path)) {
			return null;
		}
		try (InputStream in = Files.newInputStream(path)) {
			return DigestUtils.sha256Hex(in);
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

	private Map<String, ManifestEntry> downloadManifest() {
		logger.log(Level.INFO, "Downloading manifest...");

		try {
			URLConnection connection = new URL(useHttps ? "https" : "http", address.getHostString(), address.getPort(), Protocol.CURRENT_PROTOCOL.getHandler().getProtocolURL("manifest")).openConnection();
			if (!(connection instanceof HttpURLConnection)) {
				logger.log(Level.WARNING, "Could not contact update server " + describeServer());
				return Collections.emptyMap();
			}
			HttpURLConnection http = (HttpURLConnection) connection;
			try {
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

	private Map<String, ManifestEntry> parseManifest(JsonReader json) throws IOException {
		Map<String, ManifestEntry> entryMap = new HashMap<>();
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
						path = Paths.get(json.nextString());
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
			ManifestEntry entry = new ManifestEntry(category, path, new ArrayList<>(), ignoreClient);
			entryMap.put(category, entry);
			json.endObject();
		}
		json.endArray();
		return entryMap;
	}

	private Optional<Map<Path, String>> downloadHashes(String category, ManifestEntry entry) {
		logger.log(Level.INFO, "Downloading category \"" + category + "\" hashes...");

		try {
			URLConnection connection = new URL(useHttps ? "https" : "http", address.getHostString(), address.getPort(), Protocol.CURRENT_PROTOCOL.getHandler().getProtocolURL("hashes") + "?category=" + URLEncoder.encode(category, "UTF-8")).openConnection();
			if (!(connection instanceof HttpURLConnection)) {
				logger.log(Level.WARNING, "Could not contact update server");
				return Optional.empty();
			}
			HttpURLConnection http = (HttpURLConnection) connection;
			try {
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

	private Optional<Map<Path, String>> parseHashes(JsonReader json, ManifestEntry entry) throws IOException {
		Map<Path, String> hashes = new HashMap<>();
		json.beginArray();
		while (json.hasNext()) {
			json.beginObject();
			Path path = null;
			String hash = null;
			while (json.hasNext()) {
				switch (json.nextName()) {
				case "path":
					try {
						path = entry.getPath().resolve(Paths.get(json.nextString()));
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
			if (path == null || hash == null) {
				logger.log(Level.WARNING, "Illegal hashes format");
				return Optional.empty();
			}
			hashes.put(path, hash);
			json.endObject();
		}
		json.endArray();
		return Optional.of(hashes);
	}

	private Optional<Map<Path, String>> calcHashes(String category, ManifestEntry entry) {
		logger.log(Level.INFO, "Calculating category \"" + category + "\" file hashes...");

		Map<Path, String> hashes = new HashMap<>();
		try {
			Path categoryRoot = clientPath.resolve(entry.getPath());
			if (Files.exists(categoryRoot)) {
				for (Path path : (Iterable<? extends Path>) Files.walk(categoryRoot)::iterator) {
					if (!Files.isRegularFile(path)) continue;
					String relativePath = categoryRoot.relativize(path).toString().replace('\\', '/');
					if (entry.getIgnoreServer().stream().anyMatch(ignore -> PathUtils.matchWildcard(relativePath, ignore.replace('\\', '/')))) continue;
					String hash;
					try (InputStream stream = Files.newInputStream(path)) {
						hash = DigestUtils.md5Hex(stream);
					} catch (IOException e) {
						logger.log(Level.WARNING, "Could not calculate file hash", e);
						continue;
					}
					// key 保持"相对游戏目录"的形式，交给 Patcher 时它再拼上根目录
					hashes.put(entry.getPath().resolve(relativePath), hash);
				}
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Error occurred while calculating category \"" + category + "\" file hashes", e);
			return Optional.empty();
		}
		return Optional.of(hashes);
	}

	private void updateFiles(Map<Path, String> serverHashes, Map<Path, String> clientHashes) {
		logger.log(Level.INFO, "Calculating file differences...");

		Map<Path, String> filesToRemove;
		Map<Path, String> filesToUpdate;

		filesToRemove = new HashMap<>(clientHashes);
		filesToRemove.keySet().removeAll(serverHashes.keySet());
		filesToRemove.keySet().removeIf(path -> isOptedOut(path.toString()));

		filesToUpdate = new HashMap<>(serverHashes);
		filesToUpdate.entrySet().removeAll(clientHashes.entrySet());
		int ignoredByState = 0;
		int optedOut = 0;
		for (Iterator<Map.Entry<Path, String>> it = filesToUpdate.entrySet().iterator(); it.hasNext(); ) {
			Map.Entry<Path, String> entry = it.next();
			if (isOptedOut(entry.getKey().toString())) {
				it.remove();
				optedOut++;
			} else if (state.isIgnored(entry.getKey().toString(), entry.getValue())) {
				it.remove();
				ignoredByState++;
			}
		}
		if (ignoredByState > 0) {
			logger.log(Level.INFO, "Skipping " + ignoredByState + " file(s) that are rewritten locally on every launch");
		}
		if (optedOut > 0) {
			logger.log(Level.INFO, "Skipping " + optedOut + " file(s) the client opted out of");
		}

		filesToRemove.keySet().forEach(path -> logger.log(Level.INFO, "Found file \"" + path + "\" to remove"));
		filesToUpdate.keySet().forEach(path -> logger.log(Level.INFO, "Found file \"" + path + "\" to update"));

		for (Map.Entry<Path, String> entry : filesToUpdate.entrySet()) {
			state.markPending(entry.getKey().toString(), entry.getValue());
		}
		state.save(clientPath, logger);

		applyChanges(filesToRemove, filesToUpdate, false);
	}

	/**
	 * 把差异交给 Patcher 子进程执行（下载 + 校验 + 落盘），随后退出游戏。
	 *
	 * <p>写入 Patcher 的协议：{@code int version, UTF host, int port, UTF root,
	 * UTF authKey, boolean useHttps, boolean contentAddressed, int removeCount, (UTF path, UTF hash)*,
	 * int updateCount, (UTF path, UTF sha256)*}。contentAddressed 为真时走
	 * {@code /v3/file?sha256=} 并校验 sha256；为假时保留旧版 md5 流程。</p>
	 */
	private void applyChanges(Map<Path, String> filesToRemove, Map<Path, String> filesToUpdate, boolean contentAddressed) {
		if (filesToRemove.isEmpty() && filesToUpdate.isEmpty()) {
			logger.log(Level.INFO, "No updates found");
			return;
		}

		if (!Files.isRegularFile(patcherPath)) {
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
				for (Map.Entry<Path, String> entry : filesToRemove.entrySet()) {
					stream.writeUTF(entry.getKey().toString());
					stream.writeUTF(entry.getValue());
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
