package org.skycraft.updater.core.data;

import java.nio.file.Path;

/**
 * 客户端运行时数据统一放 {@code config/SkyCraftUpdater/}，不再散落在实例根目录。
 *
 * <p>包含：update.json、update-cache.json、update-state.json、update-applied.json、
 * skycraft-updater*.log，以及补丁进程副本的 temp/ 子目录。</p>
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
}