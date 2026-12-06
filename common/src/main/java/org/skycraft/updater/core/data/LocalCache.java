package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 客户端本地哈希缓存：路径 → (大小, 修改时间, sha256)。
 *
 * <p>上次启动校验通过的文件，只要大小和 mtime 没变、且服务端清单里这条记录也没变，
 * 本次就可以跳过重新计算 SHA-256。文件被玩家改动后 mtime/size 变化，缓存自动失效。</p>
 */
public final class LocalCache {
	public static final String FILE_NAME = "update-cache.json";

	public static final class Entry {
		private final long size;
		private final long modified;
		private final String sha256;
		private final String modid;

		public Entry(long size, long modified, String sha256, String modid) {
			this.size = size;
			this.modified = modified;
			this.sha256 = sha256;
			this.modid = modid;
		}

		public long getSize() {
			return size;
		}

		public long getModified() {
			return modified;
		}

		public String getSha256() {
			return sha256;
		}

		/** 缓存过的 modid；没算过或文件已变则为 null。 */
		public String getModid() {
			return modid;
		}
	}

	private final Map<String, Entry> entries;

	private LocalCache(Map<String, Entry> entries) {
		this.entries = entries;
	}

	public static LocalCache empty() {
		return new LocalCache(new LinkedHashMap<String, Entry>());
	}

	public Entry get(String path) {
		return entries.get(path);
	}

	public void put(String path, long size, long modified, String sha256) {
		Entry old = entries.get(path);
		// modid 按路径复用：同一个文件名的 jar 升级版本后 modid 不会变
		entries.put(path, new Entry(size, modified, sha256, old == null ? null : old.getModid()));
	}

	/** 只更新 modid；文件大小/mtime 没变时保留已算好的 sha256，避免下次重复算。 */
	public void putModid(String path, long size, long modified, String modid) {
		Entry old = entries.get(path);
		String sha256 = old != null && old.getSize() == size && old.getModified() == modified ? old.getSha256() : null;
		entries.put(path, new Entry(size, modified, sha256, modid));
	}

	public void remove(String path) {
		entries.remove(path);
	}

	/** 只保留清单里的路径 + {@code mods} 下的 jar（后者用来复用已算过的 modid）。 */
	public void retainOnly(Iterable<String> paths) {
		java.util.Set<String> keep = new java.util.HashSet<>();
		for (String path : paths) {
			keep.add(path);
		}
		entries.keySet().removeIf(key -> !keep.contains(key) && !isModJar(key));
	}

	private static boolean isModJar(String path) {
		String lower = path.replace('\\', '/').toLowerCase();
		return lower.startsWith("mods/") && lower.endsWith(".jar");
	}

	public int size() {
		return entries.size();
	}

	public static LocalCache load(Path file) {
		if (!Files.isRegularFile(file)) {
			return empty();
		}
		Map<String, Entry> entries = new LinkedHashMap<>();
		try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8))) {
			reader.beginObject();
			while (reader.hasNext()) {
				String path = reader.nextName();
				reader.beginArray();
				long size = reader.nextLong();
				long modified = reader.nextLong();
				String sha256 = reader.nextString();
				String modid = reader.hasNext() ? reader.nextString() : null;
				reader.endArray();
				entries.put(path, new Entry(size, modified, sha256, modid));
			}
			reader.endObject();
		} catch (IOException | RuntimeException e) {
			return empty();
		}
		return new LocalCache(entries);
	}

	public void save(Path file) throws IOException {
		StringWriter out = new StringWriter();
		JsonWriter writer = new JsonWriter(out);
		writer.beginObject();
		for (Map.Entry<String, Entry> entry : entries.entrySet()) {
			writer.name(entry.getKey());
			writer.beginArray();
			writer.value(entry.getValue().size);
			writer.value(entry.getValue().modified);
			writer.value(entry.getValue().sha256);
			if (entry.getValue().modid != null) {
				writer.value(entry.getValue().modid);
			}
			writer.endArray();
		}
		writer.endObject();
		writer.flush();

		Path parent = file.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
		Files.write(tmp, out.toString().getBytes(StandardCharsets.UTF_8));
		try {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
		}
	}
}
