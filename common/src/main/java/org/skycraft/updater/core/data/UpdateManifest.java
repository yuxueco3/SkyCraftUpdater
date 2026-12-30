package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 清单式更新协议（v3）的清单模型。
 */
public final class UpdateManifest {
	public static final int SUPPORTED_SCHEMA = 1;
	public static final String SUPPORTED_HASH_ALG = "sha256";

	/** 清单（update.json）中的单个文件条目；path 始终为游戏相对路径，sha256 为小写十六进制。 */
	public static final class File {
		private final String path;
		private final String sha256;
		private final long size;
		private final String modid;

		public File(String path, String sha256, long size, String modid) {
			this.path = path;
			this.sha256 = sha256;
			this.size = size;
			this.modid = modid;
		}

		public String getPath() {
			return path;
		}

		public String getSha256() {
			return sha256;
		}

		public long getSize() {
			return size;
		}

		public String getModid() {
			return modid;
		}

		@Override
		public String toString() {
			return path + " (" + sha256 + ", " + size + " bytes)";
		}
	}

	private final int schema;
	private final String hashAlg;
	private final List<String> allow;
	private final List<String> delete;
	private final List<File> files;

	private UpdateManifest(int schema, String hashAlg, List<String> allow, List<String> delete, List<File> files) {
		this.schema = schema;
		this.hashAlg = hashAlg;
		this.allow = Collections.unmodifiableList(allow);
		this.delete = Collections.unmodifiableList(delete);
		this.files = Collections.unmodifiableList(files);
	}

	public int getSchema() {
		return schema;
	}

	public String getHashAlg() {
		return hashAlg;
	}

	public List<String> getAllow() {
		return allow;
	}

	public List<String> getDelete() {
		return delete;
	}

	public List<File> getFiles() {
		return files;
	}

	public static UpdateManifest parse(byte[] json) throws IOException {
		return parse(new String(json, StandardCharsets.UTF_8));
	}

	public static UpdateManifest parse(String json) throws IOException {
		int schema = -1;
		String hashAlg = SUPPORTED_HASH_ALG;
		List<String> allow = new ArrayList<>();
		List<String> delete = new ArrayList<>();
		List<File> files = new ArrayList<>();

		try (JsonReader reader = new JsonReader(new StringReader(json))) {
			reader.setLenient(false);
			reader.beginObject();
			while (reader.hasNext()) {
				switch (reader.nextName()) {
					case "schema":
						schema = reader.nextInt();
						break;
					case "hashAlg":
						hashAlg = reader.nextString();
						break;
					case "policy":
						readPolicy(reader, allow, delete);
						break;
					case "files":
						readFiles(reader, files);
						break;
					default:
						reader.skipValue();
				}
			}
			reader.endObject();
			if (reader.peek() != JsonToken.END_DOCUMENT) {
				throw new IOException("Unexpected content after update.json");
			}
		} catch (IllegalStateException | NumberFormatException e) {
			throw new IOException("Invalid manifest value", e);
		}

		if (schema != SUPPORTED_SCHEMA) {
			throw new IOException("Unsupported update.json schema: " + schema + " (expected " + SUPPORTED_SCHEMA + ")");
		}
		if (!SUPPORTED_HASH_ALG.equalsIgnoreCase(hashAlg)) {
			throw new IOException("Unsupported hash algorithm: " + hashAlg + " (expected " + SUPPORTED_HASH_ALG + ")");
		}
		if (files.isEmpty()) {
			throw new IOException("update.json contains no files");
		}
		Set<Path> paths = new HashSet<>();
		for (File file : files) {
			if (!paths.add(Paths.get(file.getPath()))) {
				throw new IOException("Duplicate manifest path: " + file.getPath());
			}
		}
		for (Path path : paths) {
			for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
				if (paths.contains(parent)) {
					throw new IOException("Manifest path is both a file and directory: " + parent);
				}
			}
		}
		for (int i = 0; i < delete.size(); i++) {
			delete.set(i, relativePath(delete.get(i)));
		}
		return new UpdateManifest(schema, hashAlg.toLowerCase(Locale.ROOT), allow, delete, files);
	}

	private static void readPolicy(JsonReader reader, List<String> allow, List<String> delete) throws IOException {
		reader.beginObject();
		while (reader.hasNext()) {
			switch (reader.nextName()) {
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

	private static void readStringArray(JsonReader reader, List<String> out) throws IOException {
		reader.beginArray();
		while (reader.hasNext()) {
			out.add(reader.nextString());
		}
		reader.endArray();
	}

	private static void readFiles(JsonReader reader, List<File> out) throws IOException {
		reader.beginArray();
		while (reader.hasNext()) {
			String path = null;
			String sha256 = null;
			String modid = null;
			long size = -1L;
			reader.beginObject();
			while (reader.hasNext()) {
				switch (reader.nextName()) {
					case "path":
						path = reader.nextString();
						break;
					case "sha256":
						sha256 = reader.nextString();
						break;
					case "modid":
						modid = reader.nextString();
						break;
					case "size":
						size = reader.nextLong();
						break;
					default:
						reader.skipValue();
				}
			}
			reader.endObject();
			if (path == null || sha256 == null) {
				throw new IOException("update.json entry is missing path or sha256");
			}
			if (!sha256.matches("[a-fA-F0-9]{64}")) {
				throw new IOException("Invalid SHA-256 in update.json for " + path);
			}
			out.add(new File(relativePath(path), sha256.toLowerCase(Locale.ROOT), size, modid));
		}
		reader.endArray();
	}

	private static String relativePath(String path) throws IOException {
		try {
			Path relative = Paths.get(path.replace('\\', '/')).normalize();
			if (relative.getRoot() != null || relative.toString().isEmpty() || relative.startsWith("..")) {
				throw new IOException("Not a game-relative file: " + path);
			}
			return relative.toString().replace('\\', '/');
		} catch (InvalidPathException e) {
			throw new IOException("Illegal path in update.json: " + path, e);
		}
	}
}
