package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.commons.codec.digest.DigestUtils;

/**
 * 记录"上次下载过、下次启动时又被别的程序改回去"的文件，用来打断无限更新循环。
 *
 * <p>典型场景：EuphoriaPatcher 每次启动都会重写光影的 {@code pack.json} 与语言文件。
 * 更新器把它们还原成服务端版本并退出游戏，下次启动这些文件又被改写，
 * 于是只看哈希永远是"有更新"，玩家每次启动都在下载 + 退出，进不了游戏。
 * 这里把这类文件记为"停止管理"，让游戏能正常启动；服务端内容变了（哈希不同）会自动解除。</p>
 */
public final class UpdateState {
	public static final String FILE_NAME = "update-state.json";
	/** Patcher 进程写出的"这次确实落盘成功"清单。 */
	public static final String APPLIED_FILE = "update-applied.json";
	public static final int SCHEMA = 1;

	/** Patcher 没报告成功（下载失败/被打断）时，最多重试几轮。 */
	private static final int MAX_ATTEMPTS = 2;

	private static final class Pending {
		private final String hash;
		private int attempts;

		private Pending(String hash, int attempts) {
			this.hash = hash;
			this.attempts = attempts;
		}
	}

	private final Map<String, Pending> pending = new LinkedHashMap<>();
	private final Map<String, String> ignored = new LinkedHashMap<>();
	/** 旧版本删除失败的次数（key 为相对路径），防止反复重启。 */
	private final Map<String, Integer> stale = new LinkedHashMap<>();
	private boolean dirty;

	private UpdateState() {
	}

	public static UpdateState load(Path clientPath, Logger logger) {
		UpdateState state = new UpdateState();
		Path file = ClientData.dir(clientPath).resolve(FILE_NAME);
		if (!Files.isRegularFile(file)) {
			return state;
		}
		try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
			reader.beginObject();
			while (reader.hasNext()) {
				String name = reader.nextName();
				switch (name) {
					case "pending":
						reader.beginObject();
						while (reader.hasNext()) {
							String key = normalize(reader.nextName());
							String hash = null;
							int attempts = 0;
							reader.beginObject();
							while (reader.hasNext()) {
								String field = reader.nextName();
								if ("hash".equals(field)) {
									hash = reader.nextString();
								} else if ("attempts".equals(field)) {
									attempts = reader.nextInt();
								} else {
									reader.skipValue();
								}
							}
							reader.endObject();
							if (hash != null) {
								state.pending.put(key, new Pending(hash, attempts));
							}
						}
						reader.endObject();
						break;
					case "ignored":
						reader.beginObject();
						while (reader.hasNext()) {
							String key = normalize(reader.nextName());
							state.ignored.put(key, reader.nextString());
						}
						reader.endObject();
						break;
					case "stale":
						reader.beginObject();
						while (reader.hasNext()) {
							String key = normalize(reader.nextName());
							state.stale.put(key, reader.nextInt());
						}
						reader.endObject();
						break;
					default:
						reader.skipValue();
				}
			}
			reader.endObject();
		} catch (IOException | RuntimeException e) {
			logger.log(Level.INFO, "Ignoring unusable " + FILE_NAME + ": " + e.getMessage());
			state.pending.clear();
			state.ignored.clear();
		}
		state.pending.keySet().removeIf(state.ignored::containsKey);
		return state;
	}

	public void save(Path clientPath, Logger logger) {
		if (!dirty) {
			return;
		}
		Path file = ClientData.dir(clientPath).resolve(FILE_NAME);
		Path tmp = file.resolveSibling(FILE_NAME + ".tmp");
		try {
			Path parent = file.toAbsolutePath().getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			try (Writer out = new OutputStreamWriter(Files.newOutputStream(tmp), StandardCharsets.UTF_8);
				 JsonWriter json = new JsonWriter(out)) {
				json.setIndent("  ");
				json.beginObject();
				json.name("schema").value(SCHEMA);
				json.name("ignored").beginObject();
				for (Map.Entry<String, String> entry : ignored.entrySet()) {
					json.name(entry.getKey()).value(entry.getValue());
				}
				json.endObject();
				json.name("pending").beginObject();
				for (Map.Entry<String, Pending> entry : pending.entrySet()) {
					json.name(entry.getKey());
					json.beginObject();
					json.name("hash").value(entry.getValue().hash);
					json.name("attempts").value(entry.getValue().attempts);
					json.endObject();
				}
				json.endObject();
				json.name("stale").beginObject();
				for (Map.Entry<String, Integer> entry : stale.entrySet()) {
					json.name(entry.getKey()).value(entry.getValue().intValue());
				}
				json.endObject();
				json.endObject();
			}
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
			dirty = false;
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not save " + FILE_NAME, e);
		}
	}

	/** 读出并删除 Patcher 上次留下的落盘清单。 */
	public static Set<String> readApplied(Path clientPath, Logger logger) {
		Path file = ClientData.dir(clientPath).resolve(APPLIED_FILE);
		if (!Files.isRegularFile(file)) {
			return Collections.emptySet();
		}
		Set<String> written = new LinkedHashSet<>();
		try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
			reader.beginObject();
			while (reader.hasNext()) {
				if ("written".equals(reader.nextName())) {
					reader.beginArray();
					while (reader.hasNext()) {
						written.add(normalize(reader.nextString()));
					}
					reader.endArray();
				} else {
					reader.skipValue();
				}
			}
			reader.endObject();
		} catch (IOException | RuntimeException e) {
			logger.log(Level.INFO, "Ignoring unusable " + APPLIED_FILE + ": " + e.getMessage());
		} finally {
			try {
				Files.deleteIfExists(file);
			} catch (IOException ignored) {
				// 下次启动再删也无妨
			}
		}
		return written;
	}

	/**
	 * 启动时核对上一次下载过的文件：
	 * <ul>
	 *   <li>内容已经对上 → 忘记它；</li>
	 *   <li>Patcher 报告写成功了、现在又变回去了 → 有别的程序在改它，列进"停止管理"；</li>
	 *   <li>Patcher 没报告成功 → 重试，连续 {@value #MAX_ATTEMPTS} 轮仍失败也停止管理。</li>
	 * </ul>
	 *
	 * @return 本次新停止管理的文件数
	 */
	public int reconcile(Path clientPath, Set<String> applied, Logger logger) {
		int stopped = 0;
		for (Iterator<Map.Entry<String, Pending>> it = pending.entrySet().iterator(); it.hasNext(); ) {
			Map.Entry<String, Pending> entry = it.next();
			String key = entry.getKey();
			Pending value = entry.getValue();
			Path target = clientPath.resolve(key);
			if (!Files.isRegularFile(target)) {
				// 上一轮要求下载/覆盖这个文件，现在它还不存在：说明补丁没成功（404、被取消、或名字根本
				// 对不上）。这里不能直接丢弃 pending——否则每轮都会重新排队、计数永远归零，
				// 玩家会陷入"每次启动都卡在同一个文件"的死循环。
				value.attempts++;
				dirty = true;
				if (value.attempts >= MAX_ATTEMPTS) {
					logger.log(Level.WARNING, "\"" + key + "\" is still missing after " + value.attempts
						+ " attempt(s); no longer managing it so the game can start. Delete "
						+ ClientData.dir(clientPath).resolve(FILE_NAME)
						+ " to retry, or check the server copy of that file.");
					ignored.put(key, value.hash);
					it.remove();
					stopped++;
				} else {
					logger.log(Level.WARNING, "\"" + key + "\" was not downloaded (attempt "
						+ value.attempts + " of " + MAX_ATTEMPTS + "); it will be retried on the next launch");
				}
				continue;
			}
			String local = hash(target, value.hash.length() == 64 ? "SHA-256" : "MD5");
			if (local != null && local.equalsIgnoreCase(value.hash)) {
				it.remove();
				dirty = true;
				continue;
			}
			if (applied.contains(key)) {
				logger.log(Level.WARNING, "\"" + key + "\" was updated in the previous launch but has been modified again"
					+ " by another program (for example a shader patcher mod); no longer managing it so the game can start."
					+ " It is managed again automatically once the server copy changes.");
				ignored.put(key, value.hash);
				it.remove();
				dirty = true;
				stopped++;
				continue;
			}
			value.attempts++;
			dirty = true;
			if (value.attempts >= MAX_ATTEMPTS) {
				logger.log(Level.WARNING, "\"" + key + "\" still does not match the server after "
					+ value.attempts + " attempt(s); no longer managing it.");
				ignored.put(key, value.hash);
				it.remove();
				stopped++;
			}
		}
		if (dirty) {
			save(clientPath, logger);
		}
		return stopped;
	}

	/**
	 * 该文件是否已停止管理。
	 *
	 * <p>停止记录里存的是当初"对不上"的那个哈希：服务端内容一变（哈希不同）就自动解除，
	 * 让玩家还能收到这次真正的更新。</p>
	 */
	public boolean isIgnored(String relative, String expectedHash) {
		String key = normalize(relative);
		String stored = ignored.get(key);
		if (stored == null) {
			return false;
		}
		if (expectedHash != null && stored.equalsIgnoreCase(expectedHash)) {
			return true;
		}
		ignored.remove(key);
		dirty = true;
		return false;
	}

	/** 记下"这一轮交给 Patcher 的文件"，下次启动用它判断更新有没有真的生效。 */
	public void markPending(String relative, String expectedHash) {
		String key = normalize(relative);
		Pending existing = pending.get(key);
		if (existing != null && existing.hash.equalsIgnoreCase(expectedHash)) {
			return;
		}
		pending.put(key, new Pending(expectedHash, 0));
		dirty = true;
	}

	public void clearPending(String relative) {
		if (pending.remove(normalize(relative)) != null) {
			dirty = true;
		}
	}

	/** 清单里已经没有的路径不再跟踪。 */
	public void retainPending(Set<String> manifestPaths) {
		for (Iterator<String> it = pending.keySet().iterator(); it.hasNext(); ) {
			if (!manifestPaths.contains(it.next())) {
				it.remove();
				dirty = true;
			}
		}
	}

	public int getIgnoredCount() {
		return ignored.size();
	}

	/** 已停止管理的相对路径（用于在日志里提醒玩家为什么某个文件一直没更新）。 */
	public Set<String> getIgnoredPaths() {
		return Collections.unmodifiableSet(ignored.keySet());
	}

	/** 该旧版本已经排给补丁进程删过几次。 */
	public int staleAttempts(String relative) {
		Integer count = stale.get(normalize(relative));
		return count == null ? 0 : count.intValue();
	}

	public void markStalePending(String relative) {
		String key = normalize(relative);
		Integer count = stale.get(key);
		stale.put(key, Integer.valueOf(count == null ? 1 : count.intValue() + 1));
		dirty = true;
	}

	public void clearStale(String relative) {
		if (stale.remove(normalize(relative)) != null) {
			dirty = true;
		}
	}

	/** 文件已经被删掉的，把它的失败计数一并清掉。 */
	public void pruneStale(Path clientPath) {
		for (Iterator<String> it = stale.keySet().iterator(); it.hasNext(); ) {
			if (!Files.isRegularFile(clientPath.resolve(it.next()))) {
				it.remove();
				dirty = true;
			}
		}
	}

	private static String hash(Path path, String algorithm) {
		try (InputStream in = Files.newInputStream(path)) {
			return "MD5".equals(algorithm) ? DigestUtils.md5Hex(in) : DigestUtils.sha256Hex(in);
		} catch (IOException e) {
			return null;
		}
	}

	private static String normalize(String path) {
		return path.replace('\\', '/');
	}
}
