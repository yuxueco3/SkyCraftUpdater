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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.ProgressMonitor;
import javax.swing.SwingConstants;
import org.apache.commons.codec.digest.DigestUtils;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.UpdateState;
import org.skycraft.updater.translate.TranslateManager;
import org.skycraft.updater.translate.TranslateMessage;

/**
 * 独立进程里执行的补丁器：接收父进程通过 stdin 传入的差异清单，
 * 下载、校验、落盘，然后由父进程退出游戏。
 *
 * <p>stdin 协议 4 支持将 shared key 和 HTTPS 开关传给补丁器，并分别记录清单式/旧版下载模式；
 * 也可读取旧版 stdin 协议 1/2/3。清单式更新下载完成后强制校验 sha256，校验通过才用
 * 原子移动替换目标文件，失败最多重试 {@value #MAX_ATTEMPTS} 次。</p>
 */
public final class Patcher implements Runnable {
	/** 与 Updater 约定的 stdin 协议版本。 */
	public static final int PROTOCOL_VERSION = 4;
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
	private int protocolVersion = 1;
	private String authKey = "";
	private boolean useHttps;
	private boolean contentAddressed;
	private Path filesPath;
	private Map<Path, String> filesToRemove;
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
					String key = failedFiles > 0 ? "patcher.partial-error-dialog.message" : "patcher.download-error-dialog.message";
					JOptionPane.showMessageDialog(
						mainFrame,
						TranslateMessage.of(key).with("count", failedFiles).translate(translateManager),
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
			protocolVersion = stream.readInt();
			serverIp = stream.readUTF();
			serverPort = stream.readInt();
			filesPath = Paths.get(stream.readUTF());
			if (protocolVersion >= 3) {
				authKey = stream.readUTF();
				if (protocolVersion >= 4) {
					useHttps = stream.readBoolean();
				}
				contentAddressed = stream.readBoolean();
			} else {
				contentAddressed = protocolVersion >= 2;
			}
			int filesToRemoveSize = stream.readInt();
			filesToRemove = new HashMap<>();
			for (int i = 0; i < filesToRemoveSize; i++) {
				Path path = Paths.get(stream.readUTF());
				String hash = stream.readUTF();
				filesToRemove.put(path, hash);
			}
			int filesToUpdateSize = stream.readInt();
			filesToUpdate = new HashMap<>();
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
				while (patcherThread.isAlive() || !progressMonitor.isCanceled()) {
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
		logger.log(Level.INFO, "Applying " + total + " change(s), protocol " + protocolVersion);
		updateProgress(0, total);

		Set<String> written = new LinkedHashSet<>();
		List<String> failed = new ArrayList<>();
		int done = 0;
		try {
			// 先下载/替换，再删旧版本：万一下载失败，客户端的更新器本身还在，不至于把唯一的 jar 删没了
			for (Map.Entry<Path, String> entry : filesToUpdate.entrySet()) {
				if (cancelled) {
					logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
					writeApplied(written);
					return false;
				}
				Path target = resolveTarget(entry.getKey());
				if (target == null) {
					failed.add(entry.getKey().toString().replace('\\', '/'));
					updateProgress(++done, total);
					continue;
				}
				logger.log(Level.INFO, TranslateMessage.of("patcher.log.updating-file")
					.with("file", entry.getKey())
					.translate(translateManager));
				if (!downloadVerified(target, entry.getValue())) {
					if (cancelled) {
						writeApplied(written);
						return false;
					}
					// 单个文件失败不能中断整批：否则一个坏条目会让其余文件永远更新不上，
					// 而且每次启动都卡在同一处。失败的在下一轮重试。
					failed.add(entry.getKey().toString().replace('\\', '/'));
					updateProgress(++done, total);
					continue;
				}
				written.add(entry.getKey().toString().replace('\\', '/'));
				updateProgress(++done, total);
			}

			for (Map.Entry<Path, String> entry : filesToRemove.entrySet()) {
				Path target = resolveTarget(entry.getKey());
				if (target == null) {
					updateProgress(++done, total);
					continue;
				}
				logger.log(Level.INFO, TranslateMessage.of("patcher.log.removing-file")
					.with("file", entry.getKey())
					.translate(translateManager));
				if (!deleteWithRetry(target)) {
					logger.log(Level.SEVERE, "Could not delete " + target
						+ " (still in use); the updater will retry on the next launch");
				}
				updateProgress(++done, total);
			}
		} catch (IOException e) {
			logger.log(Level.SEVERE, TranslateMessage.of("patcher.log.apply-update-failed").translate(translateManager), e);
			writeApplied(written);
			failedFiles = failed.size();
			return false;
		}
		writeApplied(written);
		failedFiles = failed.size();
		if (!failed.isEmpty()) {
			logger.log(Level.SEVERE, failed.size() + " of " + filesToUpdate.size()
				+ " file(s) could not be downloaded, " + written.size() + " were updated successfully");
			for (String path : failed) {
				logger.log(Level.SEVERE, "  failed: " + path);
			}
			logger.log(Level.WARNING, "The updater will retry the failed file(s) on the next launch");
			return false;
		}
		return true;
	}

	/**
	 * 记下这次确实写进磁盘的文件，下次启动用它区分"下载没生效"和"下载成功了但被别的程序改回去"。
	 */
	private void writeApplied(Set<String> written) {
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
		if (!target.startsWith(root)) {
			logger.log(Level.WARNING, "Refusing to touch a path outside the game directory: " + relative);
			return null;
		}
		return target;
	}

	/** 下载到同目录的 .part，校验通过后原子替换目标文件。 */
	private boolean downloadVerified(Path target, String expectedHash) throws IOException {
		Path parent = target.getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path part = target.resolveSibling(target.getFileName().toString() + ".part");

		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			if (cancelled) {
				logger.log(Level.INFO, TranslateMessage.of("patcher.log.update-cancelled").translate(translateManager));
				return false;
			}
			try {
				if (!downloadTo(part, expectedHash)) {
					return false;
				}
				if (protocolVersion < 2) {
					moveIntoPlace(part, target);
					return true;
				}
				String actual = sha256(part);
				if (expectedHash.equalsIgnoreCase(actual)) {
					moveIntoPlace(part, target);
					logger.log(Level.INFO, "Verified and updated " + target.getFileName());
					return true;
				}
				logger.log(Level.WARNING, "Hash mismatch for " + target.getFileName()
					+ " (attempt " + attempt + "/" + MAX_ATTEMPTS + "): expected " + expectedHash + " but was " + actual);
			} catch (IOException e) {
				logger.log(Level.WARNING, "Download failed for " + target.getFileName()
					+ " (attempt " + attempt + "/" + MAX_ATTEMPTS + ")", e);
			} finally {
				if (Files.exists(part) && !cancelled) {
					Files.deleteIfExists(part);
				}
			}
		}

		logger.log(Level.SEVERE, "Giving up after " + MAX_ATTEMPTS + " attempt(s): " + target.getFileName());
		return false;
	}

	private boolean downloadTo(Path destination, String hash) throws IOException {
		String pathAndQuery = contentAddressed
			? "/v3/file?sha256=" + URLEncoder.encode(hash, "UTF-8")
			: "/download?hash=" + URLEncoder.encode(hash, "UTF-8");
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

	private static String sha256(Path path) throws IOException {
		try (InputStream in = Files.newInputStream(path)) {
			return DigestUtils.sha256Hex(in);
		}
	}

	private static void moveIntoPlace(Path source, Path target) throws IOException {
		try {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static void main(String[] args) {
		Logger logger = Logger.getLogger("Patcher");
		// 日志文件等 readInput() 拿到游戏目录后再挂，落到 config/SkyCraftUpdater/ 下
		Patcher patcher = new Patcher(logger);
		patcher.run();
	}

	private void attachFileLogger() {
		if (filesPath == null) {
			return;
		}
		try {
			Path dir = ClientData.dir(filesPath);
			Files.createDirectories(dir);
			FileHandler fileHandler = new FileHandler(dir.resolve(PATCHER_LOG).toString(), true);
			fileHandler.setFormatter(new SimpleFormatter());
			logger.addHandler(fileHandler);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not open " + PATCHER_LOG, e);
		}
	}
}
