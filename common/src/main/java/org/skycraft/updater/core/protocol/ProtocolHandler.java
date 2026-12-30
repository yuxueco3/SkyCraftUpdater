package org.skycraft.updater.core.protocol;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.stream.Stream;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang.StringEscapeUtils;
import org.skycraft.updater.core.Protocol;
import org.skycraft.updater.core.Provider;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.utils.PathUtils;

/** 旧协议（v1 / v2）共享处理器，通过路径前缀和是否输出 {@code ignore-client} 区分。 */
public final class ProtocolHandler {
	public static final class ManifestEntry {
		private final String category;
		private final Path path;
		private final List<String> ignoreServer;
		private final List<String> ignoreClient;

		public ManifestEntry(String category, Path path, List<String> ignoreServer, List<String> ignoreClient) {
			this.category = category;
			this.path = path;
			this.ignoreServer = ignoreServer;
			this.ignoreClient = ignoreClient;
		}

		public String getCategory() {
			return category;
		}

		public Path getPath() {
			return path;
		}

		public List<String> getIgnoreServer() {
			return ignoreServer;
		}

		public List<String> getIgnoreClient() {
			return ignoreClient;
		}
	}

	private static final class PrecachedCategory {
		final ManifestEntry entry;
		final String hashesJson;

		PrecachedCategory(ManifestEntry entry, String hashesJson) {
			this.entry = entry;
			this.hashesJson = hashesJson;
		}
	}

	private final Protocol protocol;
	private final String protocolURLPath;
	private final boolean includeIgnoreClient;
	private Map<String, ManifestEntry> entryMap;
	private Map<String, PrecachedCategory> precachedMap;
	private String precachedManifestJSON;
	private Map<String, Path> globalFiles;

	public ProtocolHandler(Protocol protocol, String protocolURLPath, boolean includeIgnoreClient) {
		this.protocol = protocol;
		this.protocolURLPath = protocolURLPath;
		this.includeIgnoreClient = includeIgnoreClient;
	}

	public Protocol getProtocol() {
		return protocol;
	}

	public String getProtocolURL(String url) {
		return protocolURLPath == null ? "/" + url : "/" + protocolURLPath + "/" + url;
	}

	public boolean precacheManifest(Provider provider, JsonReader reader) throws IOException, IllegalStateException {
		Map<String, ManifestEntry> parsed = new HashMap<>();
		StringWriter out = new StringWriter();
		try (JsonWriter writer = new JsonWriter(out)) {
			writer.setIndent("    ");
			reader.beginArray();
			writer.beginArray();
			while (reader.hasNext()) {
				reader.beginObject();
				writer.beginObject();
				String category = null;
				Path path = null;
				List<String> ignoreServer = new ArrayList<>();
				List<String> ignoreClient = new ArrayList<>();
				while (reader.hasNext()) {
					switch (reader.nextName()) {
						case "category":
							category = reader.nextString();
							writer.name("category").value(category);
							break;
						case "path":
							try {
								path = Paths.get(reader.nextString());
							} catch (InvalidPathException e) {
								provider.getLogger().log(Level.WARNING, "Illegal manifest format", e);
								return false;
							}
							writer.name("path").value(path.toString().replace('\\', '/'));
							break;
						case "ignore-server":
							reader.beginArray();
							while (reader.hasNext()) {
								ignoreServer.add(reader.nextString());
							}
							reader.endArray();
							break;
						case "ignore-client":
							reader.beginArray();
							if (includeIgnoreClient) {
								writer.name("ignore-client").beginArray();
							}
							while (reader.hasNext()) {
								String ignore = reader.nextString();
								ignoreClient.add(ignore);
								if (includeIgnoreClient) {
									writer.value(ignore);
								}
							}
							if (includeIgnoreClient) {
								writer.endArray();
							}
							reader.endArray();
							break;
						default:
							reader.skipValue();
					}
				}
				if (category == null || path == null) {
					provider.getLogger().log(Level.WARNING, "Illegal manifest format");
					return false;
				}
				parsed.put(category, new ManifestEntry(category, path, ignoreServer, ignoreClient));
				writer.endObject();
				reader.endObject();
			}
			writer.endArray();
			reader.endArray();
		}
		this.entryMap = parsed;
		this.precachedManifestJSON = out.toString();
		return true;
	}

	public boolean precacheHashes(Provider provider) {
		Map<String, PrecachedCategory> categories = new HashMap<>();
		Map<String, Path> files = new HashMap<>();
		for (Map.Entry<String, ManifestEntry> mapEntry : entryMap.entrySet()) {
			String category = mapEntry.getKey();
			ManifestEntry entry = mapEntry.getValue();
			StringWriter out = new StringWriter();
			try (JsonWriter writer = new JsonWriter(out)) {
				writer.setIndent("    ");
				writer.beginArray();
				Path categoryPath = provider.getClientPath().resolve(entry.getPath());
				if (Files.exists(categoryPath)) {
					try (Stream<Path> walk = Files.walk(categoryPath)) {
						for (Path path : (Iterable<Path>) walk::iterator) {
							if (!Files.isRegularFile(path)) continue;
							String relativePath = categoryPath.relativize(path).toString().replace('\\', '/');
							if (entry.getIgnoreServer().stream().anyMatch(ignore -> PathUtils.matchWildcard(relativePath, ignore.replace('\\', '/')))) continue;
							String hash;
							try {
								hash = ClientData.md5(path);
							} catch (IOException e) {
								provider.getLogger().log(Level.WARNING, "Could not calculate file hash", e);
								continue;
							}
							files.put(hash, path);
							writer.beginObject();
							writer.name("path").value(relativePath);
							writer.name("hash").value(hash);
							writer.endObject();
							provider.getLogger().log(Level.INFO, "Found category \"" + category + "\" file \"" + relativePath + "\" with hash \"" + hash + "\"");
						}
					}
				}
				writer.endArray();
			} catch (IOException e) {
				provider.getLogger().log(Level.SEVERE, "Error occurred while precaching file hashes", e);
				return false;
			}
			categories.put(category, new PrecachedCategory(entry, out.toString()));
		}
		this.precachedMap = categories;
		this.globalFiles = files;
		return true;
	}

	public void handleManifest(Provider provider, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if (precachedManifestJSON == null) {
			resp.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		provider.getLogger().log(Level.INFO, "Sending manifest to client " + req.getRemoteAddr());
		resp.setContentType("application/json; charset=utf-8");
		try (PrintWriter out = resp.getWriter()) {
			out.write(precachedManifestJSON);
		}
	}

	public void handleHashes(Provider provider, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if (precachedMap == null) {
			if (protocol != Protocol.CURRENT_PROTOCOL) {
				Protocol.CURRENT_PROTOCOL.getHandler().handleHashes(provider, req, resp);
				return;
			}
			resp.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		String categoryName = req.getParameter("category");
		PrecachedCategory category = categoryName == null ? null : precachedMap.get(categoryName);
		if (category == null) {
			resp.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		provider.getLogger().log(Level.INFO, "Sending category \"" + category.entry.getCategory() + "\" hashes to client " + req.getRemoteAddr());
		resp.setContentType("application/json; charset=utf-8");
		try (PrintWriter out = resp.getWriter()) {
			out.write(category.hashesJson);
		}
	}

	public void handleDownload(Provider provider, HttpServletRequest req, HttpServletResponse resp) throws IOException {
		if (globalFiles == null) {
			if (protocol != Protocol.CURRENT_PROTOCOL) {
				Protocol.CURRENT_PROTOCOL.getHandler().handleDownload(provider, req, resp);
				return;
			}
			resp.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		String hash = req.getParameter("hash");
		Path path = hash == null ? null : globalFiles.get(hash);
		if (path == null) {
			resp.sendError(HttpServletResponse.SC_NOT_FOUND);
			return;
		}
		provider.getLogger().log(Level.INFO, "Sending category file \"" + path + "\" with hash \"" + hash + "\" to client " + req.getRemoteAddr());
		resp.setContentType("application/octet-stream");
		resp.setHeader("Content-Disposition", "attachment; filename=" + StringEscapeUtils.escapeJava(path.getFileName().toString()));
		try (InputStream in = Files.newInputStream(path); OutputStream out = resp.getOutputStream()) {
			IOUtils.copy(in, out);
		}
	}
}
