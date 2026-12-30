package org.skycraft.updater.core;

import com.google.gson.stream.JsonWriter;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Toolkit;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.ProgressMonitor;
import javax.swing.SwingConstants;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.UpdateState;
import org.skycraft.updater.translate.TranslateManager;
import org.skycraft.updater.translate.TranslateMessage;
import org.skycraft.updater.utils.ModJarUtils;

/**
 * 独立进程里执行的补丁器：接收父进程通过 stdin 传入的差异清单，
 * 下载、校验、落盘，然后由父进程退出游戏。
 *
 * <p>stdin 协议 1 支持将 shared key、HTTPS 开关和清单式/旧版下载模式传给补丁器，
 * 并在每个删除项中附带期望的替代路径与 modid，以验证实际落盘的替代版本。
 * 清单式更新下载完成后强制校验 SHA-256，校验通过才用
 * 原子移动替换目标文件，失败最多重试 {@value #MAX_ATTEMPTS} 次。</p>
 */
public final class Patcher implements Runnable {
	/** 与 Updater 约定的 stdin 协议版本。 */
	public static final int PROTOCOL_VERSION = 1;
	/** 客户端日志文件名，落在 {@link ClientData#DIR} 下。 */
	public static final String PATCHER_LOG = "skycraft-updater-patcher.log";

	private static final int MAX_ATTEMPTS = 3;
	/** 删除被占用的文件时最多重试几次、间隔多久。 */
	private static final int DELETE_ATTEMPTS = 20;
	private static final long DELETE_RETRY_MILLIS = 250L;

	private final Logger logger;
	private final TranslateManager translateManager;
	private ProgressMonitor progressMonitor;
	private volatile boolean cancelled;
	private String serverIp;
	private int serverPort;
	private String authKey = "";
	private boolean useHttps;
	private boolean contentAddressed;
	private Path filesPath;
	private Map<Path, String> filesToRemove;
	/** removal path -> 必须已成功安装的替换文件相对路径；空字符串表示独立删除。 */
	private final Map<Path, String> removalRequirements = new HashMap<>();
	private final Map<Path, String> removalModIds = new HashMap<>();
	private final Map<Path, String> expectedModIds = new HashMap<>();
	private Map<Path, String> filesToUpdate;
	/** 最近一次 applyUpdates 里下载失败的条目数，用于选择提示文案。 */
	private int failedFiles;

	public Patcher(Logger logger) {
		this.logger = logger;
		this.translateManager = TranslateManager.loadInternalLanguagePackages(logger);
	}

	@Override
	public void run() {
		JFrame mainFrame = new JFrame(TranslateMessage.of("patcher.main-frame.title").translate(translateManager));
		mainFrame.setMinimumSize(new Dimension(400, 150));
		Dimension screenSize = Toolkit.getDefaultToolkit().getScreenSize();
		mainFrame.setLocation(screenSize.width / 2 - mainFrame.getSize().width / 2, screenSize.height / 2 - mainFrame.getSize().height / 2);
		mainFrame.setLayout(new BorderLayout());
		mainFrame.add(new JLabel(TranslateMessage.of("patcher.main-frame.message").translate(translateManager), SwingConstants.CENTER), BorderLayout.CENTER);
		mainFrame.pack();
		mainFrame.setVisible(true);
		mainFrame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
		try {
			progressMonitor = new ProgressMonitor(
				mainFrame,
				TranslateMessage.of("patcher.main-frame.progress.message").translate(translateManager),
				"", 0, 100
			);
			if (!readInput()) {
				JOptionPane.showMessageDialog(
					mainFrame,
					TranslateMessage.of("patcher.input-read-error-dialog.message").translate(translateManager),
					TranslateMessage.of("patcher.input-read-error-dialog.title").translate(translateManager),
					JOptionPane.ERROR_MESSAGE
				);
				return;
			}
			startMonitor();
			attachFileLogger();
			logger.log(Level.INFO, TranslateMessage.of("patcher.log.waiting-minecraft").translate(translateManager));
			try {
				Thread.sleep(3000L);
			} catch (InterruptedException e) {
				if (cancelled) {
					logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
					return;
				}
			}
			if (!applyUpdates()) {
				if (!cancelled) {
					// 部分失败也要说清楚"其余已更新"，否则玩家会以为整包都没动
					JOptionPane.showMessageDialog(
						mainFrame,
						TranslateMessage.of("patcher.partial-error-dialog.message").with("count", failedFiles).translate(translateManager),
						TranslateMessage.of("patcher.download-error-dialog.title").translate(translateManager),
						JOptionPane.INFORMATION_MESSAGE
					);
				}
				return;
			}
			logger.log(Level.INFO, TranslateMessage.of("patcher.updated-dialog.message").translate(translateManager));
			JOptionPane.showMessageDialog(
				mainFrame,
				TranslateMessage.of("patcher.updated-dialog.message").translate(translateManager),
				TranslateMessage.of("patcher.updated-dialog.title").translate(translateManager),
				JOptionPane.INFORMATION_MESSAGE
			);
		} finally {
			mainFrame.dispose();
		}
	}

	private boolean readInput() {
		try (DataInputStream stream = new DataInputStream(System.in)) {
			int protocolVersion = stream.readInt();
			if (protocolVersion != PROTOCOL_VERSION) {
				throw new IOException("Unsupported patch protocol " + protocolVersion);
			}
			serverIp = stream.readUTF();
			serverPort = stream.readInt();
			filesPath = Paths.get(stream.readUTF());
			authKey = stream.readUTF();
			useHttps = stream.readBoolean();
			contentAddressed = stream.readBoolean();
			int filesToRemoveSize = stream.readInt();
			filesToRemove = new LinkedHashMap<>();
			for (int i = 0; i < filesToRemoveSize; i++) {
				Path path = Paths.get(stream.readUTF());
				String hash = stream.readUTF();
				String requiredUpdate = stream.readUTF();
				String modId = stream.readUTF();
				removalModIds.put(path, modId);
				if (!requiredUpdate.isEmpty() && !modId.isEmpty()) {
					expectedModIds.put(Paths.get(requiredUpdate), modId);
				}
				filesToRemove.put(path, hash);
				removalRequirements.put(path, requiredUpdate);
			}
			int filesToUpdateSize = stream.readInt();
			filesToUpdate = new LinkedHashMap<>();
			for (int i = 0; i < filesToUpdateSize; i++) {
				Path path = Paths.get(stream.readUTF());
				String hash = stream.readUTF();
				filesToUpdate.put(path, hash);
			}
			return true;
		} catch (IOException | InvalidPathException e) {
			logger.log(Level.SEVERE, TranslateMessage.of("patcher.input-read-error-dialog.message").translate(translateManager), e);
			return false;
		}
	}

	private void startMonitor() {
		Thread patcherThread = Thread.currentThread();
		Thread monitorThread = new Thread(() -> {
			progressMonitor.setProgress(0);
			try {
				while (patcherThread.isAlive() && !progressMonitor.isCanceled()) {
					try {
						// 不要 Thread.yield() 空转，否则补丁期间会白烧一个核心
						Thread.sleep(100L);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						break;
					}
				}
			} finally {
				if (progressMonitor.isCanceled()) {
					cancelled = true;
					patcherThread.interrupt();
				}
				progressMonitor.close();
			}
		});
		monitorThread.setDaemon(true);
		monitorThread.start();
	}

	private void updateProgress(int done, int total) {
		if (progressMonitor == null) {
			return;
		}
		int percent = total <= 0 ? 100 : (int) ((float) done / (float) total * 100f);
		progressMonitor.setProgress(percent);
		progressMonitor.setNote(TranslateMessage.of("patcher.main-frame.progress.apply-update-note")
			.with("progress", done)
			.with("total", total)
			.translate(translateManager)
		);
	}

	private boolean applyUpdates() {
		int total = filesToRemove.size() + filesToUpdate.size();
		logger.info("Applying " + total + " change(s), protocol " + PROTOCOL_VERSION);
		updateProgress(0, total);
		Set<String> attempted = new LinkedHashSet<>();
		Set<String> written = new LinkedHashSet<>();
		List<String> failed = new ArrayList<>();
		List<String> failedDeletes = new ArrayList<>();
		UpdateState state = UpdateState.load(filesPath, logger);
		Map<Path, DirectoryReplacement> migrations = new LinkedHashMap<>();
		Map<Path, DirectoryReplacement> children = new HashMap<>();
		// A blocking file is consumed by the migration, never by the ordinary delete loop.
		for (Path path : filesToUpdate.keySet()) {
			for (Path parent = path.getParent(); parent != null; parent = parent.getParent()) {
				if (filesToRemove.containsKey(parent)) {
					Path original = resolveTarget(parent);
					if (original != null && removalModIds.getOrDefault(parent, "").isEmpty()
						&& removalRequirements.getOrDefault(parent, "").isEmpty()
						&& Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)) {
						DirectoryReplacement group = migrations.computeIfAbsent(parent,
							ignored -> new DirectoryReplacement(original));
						group.children.add(path);
						children.put(path, group);
					}
					break;
				}
			}
		}
		int done = 0;
		try {
			for (Map.Entry<Path, String> entry : filesToUpdate.entrySet()) {
				if (cancelled) {
					return false;
				}
				Path path = entry.getKey();
				String name = relative(path);
				attempted.add(name);
				try {
					Path target = resolveTarget(path);
					if (target == null || (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
						&& !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS))) {
						throw new IOException("Cannot replace a non-file: " + name);
					}
					DirectoryReplacement group = children.get(path);
					if (group != null) {
						target = group.destination(target);
					}
					logger.info(TranslateMessage.of("patcher.log.updating-file")
						.with("file", path).translate(translateManager));
					if (!downloadVerified(target, entry.getValue(), expectedModIds.get(path))) {
						if (cancelled) {
							attempted.remove(name);
							return false;
						}
						failed.add(name);
					} else if (group != null) {
						group.staged.add(path);
					} else {
						written.add(name);
					}
				} catch (IOException | SecurityException e) {
					// Directory creation and temporary file cleanup can also fail per file.
					logger.log(Level.WARNING, "Could not install " + name, e);
					failed.add(name);
				}
				updateProgress(++done, total);
			}

			for (Map.Entry<Path, DirectoryReplacement> entry : migrations.entrySet()) {
				if (cancelled) {
					return false;
				}
				DirectoryReplacement group = entry.getValue();
				String old = relative(entry.getKey());
				if (group.staged.size() == group.children.size()) {
					try {
						group.commit(logger);
						for (Path path : group.staged) {
							written.add(relative(path));
						}
						state.clearStale(old);
					} catch (IOException e) {
						logger.log(Level.WARNING, "Could not replace file with directory " + old, e);
						for (Path path : group.staged) {
							failed.add(relative(path));
						}
					}
				} else {
					logger.warning("Keeping " + old + " because its replacement directory is incomplete");
				}
				updateProgress(++done, total);
			}

			for (Path path : filesToRemove.keySet()) {
				if (migrations.containsKey(path)) {
					continue;
				}
				if (cancelled) {
					return false;
				}
				String name = relative(path);
				String modId = removalModIds.getOrDefault(path, "");
				// Legacy hashes do not identify a mod. Only a verified self-update can
				// authorize a deletion when any legacy download was unsuccessful.
				boolean ambiguous = !contentAddressed && modId.isEmpty();
				if ((ambiguous && !failed.isEmpty()) || !replacementReady(path, modId, written)) {
					logger.info("Keeping " + name + " because a replacement is unavailable");
					updateProgress(++done, total);
					continue;
				}
				Path target = resolveTarget(path);
				logger.info(TranslateMessage.of("patcher.log.removing-file")
					.with("file", path).translate(translateManager));
				if (target == null || !deleteWithRetry(target)) {
					if (cancelled) {
						return false;
					}
					failedDeletes.add(name);
					state.markStaleFailure(name);
					logger.severe("Could not remove " + name);
				} else {
					state.clearStale(name);
					logger.info("Removed " + name);
				}
				updateProgress(++done, total);
			}
		} finally {
			for (DirectoryReplacement group : migrations.values()) {
				group.discard(logger);
				// A good sibling that was rolled back did not itself fail.
				for (Path staged : group.staged) {
					String key = relative(staged);
					if (!written.contains(key) && !failed.contains(key)) {
						attempted.remove(key);
					}
				}
			}
			state.save(filesPath, logger);
			writeApplied(written, attempted);
		}
		failedFiles = failed.size() + failedDeletes.size();
		for (String name : failed) {
			logger.severe("Download failed: " + name);
		}
		for (String name : failedDeletes) {
			logger.severe("Deletion failed: " + name);
		}
		return failedFiles == 0;
	}

	private boolean replacementReady(Path old, String modId, Set<String> written) {
		String required = removalRequirements.get(old);
		if (required == null || required.isEmpty()) {
			if (modId.isEmpty()) {
				return true;
			}
			// Legacy self-update. The server supplies no metadata, so inspect only
			// freshly verified JARs that will still be present after this patch.
			for (String file : written) {
				if (matchesMod(Paths.get(file), modId)) {
					return true;
				}
			}
			return false;
		}
		Path replacement = Paths.get(required);
		if (replacement.equals(old) || filesToRemove.containsKey(replacement)) {
			return false;
		}
		if (filesToUpdate.containsKey(replacement)) {
			if (!written.contains(relative(replacement))) {
				return false;
			}
		} else if (modId.isEmpty()) {
			// A removal with a replacement path requires a download from the same patch.
			return false;
		}
		return modId.isEmpty() || matchesMod(replacement, modId);
	}

	private boolean matchesMod(Path path, String id) {
		String name = relative(path).toLowerCase(Locale.ROOT);
		Path target = resolveTarget(path);
		return ClientData.isModJar(name) && !filesToRemove.containsKey(path)
			&& target != null && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
			&& id.equalsIgnoreCase(ModJarUtils.readModId(target));
	}

	private static String relative(Path path) {
		return path.toString().replace('\\', '/');
	}

	/**
	 * 记下这次确实写进磁盘的文件，下次启动用它区分"下载没生效"和"下载成功了但被别的程序改回去"。
	 */
	private void writeApplied(Set<String> written, Set<String> attempted) {
		if (filesPath == null) {
			return;
		}
		Path report = ClientData.dir(filesPath).resolve(UpdateState.APPLIED_FILE);
		try {
			Path parent = report.toAbsolutePath().getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			try (Writer out = new OutputStreamWriter(Files.newOutputStream(report), StandardCharsets.UTF_8);
				 JsonWriter json = new JsonWriter(out)) {
				json.beginObject();
				json.name("schema").value(UpdateState.SCHEMA);
				json.name("attempted").beginArray();
				for (String name : attempted) {
					json.value(name);
				}
				json.endArray();
				json.name("written").beginArray();
				for (String path : written) {
					json.value(path);
				}
				json.endArray();
				json.endObject();
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not write " + UpdateState.APPLIED_FILE, e);
		}
	}

	/**
	 * 删除文件，文件可能还被正在退出的游戏 JVM 占用，所以带重试。
	 *
	 * <p>更新器自己也是 mods/ 里的一个 jar，进程内删不掉它，只能靠这里在游戏退出后删。</p>
	 */
	private boolean deleteWithRetry(Path target) {
		for (int attempt = 1; attempt <= DELETE_ATTEMPTS; attempt++) {
			if (cancelled) {
				return false;
			}
			try {
				if (!Files.notExists(target) && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
					logger.warning("Refusing to remove a non-file: " + target);
					return false;
				}
				Files.deleteIfExists(target);
				return true;
			} catch (IOException e) {
				if (attempt == DELETE_ATTEMPTS) {
					logger.log(Level.WARNING, "Delete failed after " + attempt + " attempt(s): " + target, e);
					return false;
				}
				try {
					Thread.sleep(DELETE_RETRY_MILLIS);
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
		}
		return false;
	}

	/** 目标路径必须落在游戏目录内（防止清单/父进程给的路径带 {@code ..} 或绝对路径）。 */
	private Path resolveTarget(Path relative) {
		Path root = filesPath.toAbsolutePath().normalize();
		Path target = root.resolve(relative).normalize();
		if (relative.getRoot() != null || target.equals(root) || !target.startsWith(root)
			|| ClientData.isRuntimePath(relative.toString())) {
			logger.log(Level.WARNING, "Refusing to touch a path outside the game directory: " + relative);
			return null;
		}
		return target;
	}

	/** 下载到同目录的 .part，校验通过后原子替换目标文件。 */
	private boolean downloadVerified(Path target, String expectedHash, String expectedModId) throws IOException {
		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			if (cancelled) {
				logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
				return false;
			}
			Path part = Files.createTempFile(parent, ".scu-download-", ".part");
			try {
				if (!downloadTo(part, expectedHash)) {
					return false;
				}
				String actual = contentAddressed ? ClientData.sha256(part) : ClientData.md5(part);
				if (expectedHash.equalsIgnoreCase(actual)) {
					if (expectedModId != null && !expectedModId.equalsIgnoreCase(ModJarUtils.readModId(part))) {
						logger.warning("Replacement has unexpected modid: " + target);
						return false;
					}
					ClientData.moveIntoPlace(part, target);
					logger.log(Level.INFO, "Verified and updated " + target.getFileName());
					return true;
				}
				logger.log(Level.WARNING, "Hash mismatch for " + target.getFileName()
					+ " (attempt " + attempt + "/" + MAX_ATTEMPTS + "): expected " + expectedHash + " but was " + actual);
			} catch (IOException e) {
				logger.log(Level.WARNING, "Download failed for " + target.getFileName()
					+ " (attempt " + attempt + "/" + MAX_ATTEMPTS + ")", e);
			} finally {
				try {
					Files.deleteIfExists(part);
				} catch (IOException e) {
					logger.log(Level.WARNING, "Could not clean up " + part, e);
				}
			}
		}

		logger.log(Level.SEVERE, "Giving up after " + MAX_ATTEMPTS + " attempt(s): " + target.getFileName());
		return false;
	}

	private boolean downloadTo(Path destination, String hash) throws IOException {
		String pathAndQuery = contentAddressed
			? "/v3/file?sha256=" + URLEncoder.encode(hash, "UTF-8")
			: Protocol.CURRENT_PROTOCOL.getHandler().getProtocolURL("download")
				+ "?hash=" + URLEncoder.encode(hash, "UTF-8");
		URL url = new URL(useHttps ? "https" : "http", serverIp, serverPort, pathAndQuery);
		HttpURLConnection http = (HttpURLConnection) url.openConnection();
		try {
			http.setConnectTimeout(15000);
			http.setReadTimeout(60000);
			http.setRequestMethod("GET");
			UpdateAuth.apply(http, authKey);
			http.connect();
			if (cancelled) {
				logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
				return false;
			}
			int code = http.getResponseCode();
			if (code != HttpURLConnection.HTTP_OK) {
				logger.log(Level.SEVERE, TranslateMessage.of("patcher.log.download-failed-with-code")
					.with("code", code)
					.translate(translateManager));
				return false;
			}
			try (InputStream in = http.getInputStream(); OutputStream out = Files.newOutputStream(destination)) {
				byte[] buffer = new byte[1024 * 64];
				int len;
				while ((len = in.read(buffer)) >= 0) {
					if (cancelled) {
						logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
						return false;
					}
					out.write(buffer, 0, len);
				}
			}
			return true;
		} finally {
			http.disconnect();
		}
	}

	public static void main(String[] args) {
		Logger logger = Logger.getLogger("Patcher");
		// 日志文件等 readInput() 拿到游戏目录后再挂，落到 config/SkyCraftUpdater/ 下
		new Patcher(logger).run();
	}

	private void attachFileLogger() {
		if (filesPath == null) {
			return;
		}
		try {
			ClientData.attachFileLogger(filesPath, PATCHER_LOG, logger);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not open " + PATCHER_LOG, e);
		}
	}

	/** 仅当旧文件获准删除且新目录内全部子文件都已校验落盘时，才执行文件→目录替换。 */
	private static final class DirectoryReplacement {
		final Path original;
		final List<Path> children = new ArrayList<>();
		final List<Path> staged = new ArrayList<>();
		private Path scratch;

		DirectoryReplacement(Path original) {
			this.original = original;
		}

		Path destination(Path child) throws IOException {
			if (scratch == null) {
				scratch = Files.createTempDirectory(original.getParent(), ".scu-new-");
			}
			Path target = scratch.resolve(original.relativize(child)).normalize();
			if (!target.startsWith(scratch)) {
				throw new IOException("Invalid migration path: " + child);
			}
			return target;
		}

		void commit(Logger logger) throws IOException {
			if (!Files.isRegularFile(original, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("File changed during migration: " + original);
			}
			Path backup = scratch.resolveSibling(scratch.getFileName() + ".previous");
			Files.move(original, backup);
			try {
				Files.move(scratch, original);
				scratch = null;
			} catch (IOException error) {
				try {
					Files.move(backup, original);
				} catch (IOException restore) {
					logger.log(Level.SEVERE, "Original file retained at " + backup, restore);
					error.addSuppressed(restore);
				}
				throw error;
			}
			try {
				Files.delete(backup);
			} catch (IOException e) {
				logger.log(Level.WARNING, "Old copy retained at " + backup, e);
			}
		}

		void discard(Logger logger) {
			if (scratch == null) {
				return;
			}
			try (Stream<Path> files = Files.walk(scratch)) {
				for (Path p : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
					Files.deleteIfExists(p);
				}
			} catch (IOException e) {
				logger.log(Level.WARNING, "Could not remove staging directory " + scratch, e);
			}
		}
	}
}
