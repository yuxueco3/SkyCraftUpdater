package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 本地哈希/modid 缓存（{@code update-cache.json}）：路径 → [大小, 修改时间, sha256, modid?]。
 * 客户端与清单生成器共用同一套读写实现。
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

		public String getModid() {
			return modid;
		}
	}

	private final Map<String, Entry> entries;

	private LocalCache(Map<String, Entry> entries) {
		this.entries = entries;
	}

	public static LocalCache empty() {
		return new LocalCache(new LinkedHashMap<>());
	}

	public Entry get(String path) {
		return entries.get(path);
	}

	public void put(String path, long size, long modified, String sha256) {
		Entry old = entries.get(path);
		String id = old != null && old.size == size && old.modified == modified ? old.modid : null;
		entries.put(path, new Entry(size, modified, sha256, id));
	}

	public void put(String path, long size, long modified, String sha256, String modid) {
		entries.put(path, new Entry(size, modified, sha256, modid));
	}

	/** 只更新 modid；文件大小/mtime 没变时保留已算好的 sha256，避免下次重复算。 */
	public void putModid(String path, long size, long modified, String modid) {
		Entry old = entries.get(path);
		String sha256 = old != null && old.size == size && old.modified == modified ? old.sha256 : null;
		entries.put(path, new Entry(size, modified, sha256, modid));
	}

	public void remove(String path) {
		entries.remove(path);
	}

	/** 只保留清单里的路径 + {@code mods} 下的 jar（后者用来复用已算过的 modid）。 */
	public void retainOnly(Iterable<String> paths) {
		Set<String> keep = new HashSet<>();
		for (String path : paths) {
			keep.add(path);
		}
		entries.keySet().removeIf(key -> !keep.contains(key) && !ClientData.isModJar(key));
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
				String sha256 = readNullable(reader);
				String modid = reader.hasNext() ? readNullable(reader) : null;
				while (reader.hasNext()) {
					reader.skipValue();
				}
				reader.endArray();
				entries.put(path, new Entry(size, modified, sha256, modid));
			}
			reader.endObject();
		} catch (IOException | RuntimeException e) {
			return empty();
		}
		return new LocalCache(entries);
	}

	private static String readNullable(JsonReader reader) throws IOException {
		if (reader.peek() != JsonToken.NULL) {
			return reader.nextString();
		}
		reader.nextNull();
		return null;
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
		ClientData.writeAtomic(file, out.toString().getBytes(StandardCharsets.UTF_8));
	}
}
