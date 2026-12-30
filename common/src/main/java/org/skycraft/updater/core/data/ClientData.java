package org.skycraft.updater.core.data;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.logging.FileHandler;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.apache.commons.codec.digest.DigestUtils;

/**
 * 客户端运行时数据路径（统一放在 {@code config/SkyCraftUpdater/}）与共享文件工具方法。
 */
public final class ClientData {
	/** 相对游戏目录的路径，用正斜杠以便直接拼进日志与文档。 */
	public static final String DIR = "config/SkyCraftUpdater";
	public static final String TEMP_DIR = "temp";

	private ClientData() {
	}

	public static Path dir(Path gameDir) {
		return gameDir.resolve("config").resolve("SkyCraftUpdater");
	}

	public static Path tempDir(Path gameDir) {
		return dir(gameDir).resolve(TEMP_DIR);
	}

	/**
	 * True for updater-owned runtime state. These files are local bookkeeping, not client-pack content;
	 * even a manually authored manifest must not overwrite or delete them.
	 */
	public static boolean isRuntimePath(String relative) {
		if (relative == null) {
			return false;
		}
		String normalized;
		try {
			normalized = Paths.get(relative.replace('\\', '/')).normalize().toString().replace('\\', '/').toLowerCase(Locale.ROOT);
		} catch (RuntimeException e) {
			return false;
		}
		String prefix = DIR.toLowerCase(Locale.ROOT) + "/";
		if (!normalized.startsWith(prefix)) {
			return false;
		}
		String child = normalized.substring(prefix.length());
		if (child.startsWith(TEMP_DIR + "/")) {
			return true;
		}
		if (child.endsWith(".tmp")) {
			child = child.substring(0, child.length() - 4);
		}
		return "update.json".equals(child)
			|| "update-cache.json".equals(child)
			|| "update-state.json".equals(child)
			|| "update-applied.json".equals(child)
			|| (child.startsWith("skycraft-updater") && child.endsWith(".log"));
	}

	/** 只有 mods 下的 jar 才会因为重复或 modid 冲突需要特殊处理。 */
	public static boolean isModJar(String relative) {
		String lower = relative.replace('\\', '/').toLowerCase(Locale.ROOT);
		return lower.startsWith("mods/") && lower.endsWith(".jar");
	}

	/** 目标文件不存在时，把第一个存在的旧配置文件复制过去。 */
	public static Path migrateLegacyConfig(Path configDir, String targetRelative, String... legacyRelatives) throws IOException {
		Path target = configDir.resolve(targetRelative);
		if (Files.isRegularFile(target)) {
			return null;
		}
		for (String legacyRelative : legacyRelatives) {
			Path source = configDir.resolve(legacyRelative);
			if (!Files.isRegularFile(source)) {
				continue;
			}
			Path parent = target.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
			return source;
		}
		return null;
	}

	public static FileHandler attachFileLogger(Path gameDir, String fileName, Logger logger) throws IOException {
		Path logDir = dir(gameDir);
		Files.createDirectories(logDir);
		FileHandler handler = new FileHandler(logDir.resolve(fileName).toString(), true);
		handler.setFormatter(new SimpleFormatter());
		logger.addHandler(handler);
		return handler;
	}

	public static void writeAtomic(Path file, byte[] content) throws IOException {
		Path parent = file.toAbsolutePath().getParent();
		if (parent != null) {
			Files.createDirectories(parent);
		}
		Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
		Files.write(tmp, content);
		moveIntoPlace(tmp, file);
	}

	public static void moveIntoPlace(Path source, Path target) throws IOException {
		try {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static String sha256(Path path) throws IOException {
		try (InputStream in = Files.newInputStream(path)) {
			return DigestUtils.sha256Hex(in);
		}
	}

	public static String md5(Path path) throws IOException {
		try (InputStream in = Files.newInputStream(path)) {
			return DigestUtils.md5Hex(in);
		}
	}
}
