package org.skycraft.updater.core.data;

import com.google.gson.stream.JsonReader;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 清单式更新协议（v3）的清单模型。
 *
 * <pre>
 * {
 *   "schema": 1,
 *   "hashAlg": "sha256",
 *   "policy": { "allow": ["mods/player_*"], "delete": ["mods/old.jar"] },
 *   "files": [ { "path": "mods/a.jar", "sha256": "…", "size": 123 } ]
 * }
 * </pre>
 *
 * <p>客户端只处理 files 里列出的路径，清单外的文件一律不碰。</p>
 */
public final class UpdateManifest {
	public static final int SUPPORTED_SCHEMA = 1;
	public static final String SUPPORTED_HASH_ALG = "sha256";

	private final int schema;
	private final String hashAlg;
	private final List<String> allow;
	private final List<String> delete;
	private final List<UpdateFile> files;

	private UpdateManifest(int schema, String hashAlg, List<String> allow, List<String> delete, List<UpdateFile> files) {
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

	public List<UpdateFile> getFiles() {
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
		List<UpdateFile> files = new ArrayList<>();

		try (JsonReader reader = new JsonReader(new StringReader(json))) {
			reader.setLenient(false);
			reader.beginObject();
			while (reader.hasNext()) {
				String name = reader.nextName();
				switch (name) {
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
		return new UpdateManifest(schema, hashAlg.toLowerCase(), allow, delete, files);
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

	private static void readFiles(JsonReader reader, List<UpdateFile> out) throws IOException {
		reader.beginArray();
		while (reader.hasNext()) {
			String path = null;
			String sha256 = null;
			String modid = null;
			long size = -1L;
			boolean optional = false;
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
					case "optional":
						optional = reader.nextBoolean();
						break;
					default:
						reader.skipValue();
				}
			}
			reader.endObject();
			if (path == null || sha256 == null) {
				throw new IOException("update.json entry is missing path or sha256");
			}
			Path relative;
			try {
				relative = Paths.get(path);
			} catch (InvalidPathException e) {
				throw new IOException("Illegal path in update.json: " + path, e);
			}
			if (relative.isAbsolute() || relative.normalize().startsWith("..")) {
				throw new IOException("Path escapes game directory: " + path);
			}
			out.add(new UpdateFile(relative.toString().replace('\\', '/'), sha256.toLowerCase(), size, optional, modid));
		}
		reader.endArray();
	}
}
