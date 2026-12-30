package org.skycraft.updater.core;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.EarlyConfig;

/**
 * 在 Forge 起来之前跑一次更新检查的公共入口，供 RFB 插件（1.7.10）、coremod（1.12.2）
 * 与 1.16.5 的 mod 构造函数共用，同时提供 Forge 生命周期回退入口 {@link #runFromForge}。
 */
public final class EarlyUpdate {
	/** 与 Forge 侧共用：置位表示本次启动已经检查过。 */
	public static final String CHECKED_PROPERTY = "skycraft.updater.checked";
	private static final String LOG_FILE = "skycraft-updater.log";

	private EarlyUpdate() {
	}

	/**
	 * bootstrap 阶段异常必须吞掉，否则游戏直接启动失败；失败时摘掉 FileHandler 避免撞锁。
	 */
	public static boolean run(Path gameDir, Path selfJar, String configName, Runnable exit, String where) {
		Logger logger = Logger.getLogger("Updater");
		if (gameDir == null || selfJar == null) {
			logger.log(Level.INFO, "Skipping early update check: gameDir=" + gameDir + " selfJar=" + selfJar);
			return false;
		}
		Path configDir = gameDir.resolve("config");
		try {
			ClientData.migrateLegacyConfig(configDir, "SkyCraftUpdater/" + configName, configName);
		} catch (IOException e) {
			logger.log(Level.WARNING, "Could not migrate legacy config", e);
		}

		EarlyConfig config;
		try {
			config = EarlyConfig.load(configDir, configName);
		} catch (IOException | RuntimeException e) {
			logger.log(Level.WARNING, "Could not read " + configName, e);
			return false;
		}
		if (config == null) {
			logger.log(Level.INFO, "No usable " + configName + " for the early check, deferring to the Forge side");
			return false;
		}
		if (!config.enableUpdate) {
			return false;
		}

		FileHandler handler = null;
		try {
			handler = ClientData.attachFileLogger(gameDir, LOG_FILE, logger);
			logger.log(Level.INFO, "Early update check during " + where + " (before any mod is loaded)");
			new Updater(
				logger,
				new InetSocketAddress(config.serverIp, config.serverPort),
				selfJar,
				gameDir,
				config.ignores,
				exit,
				"updater",
				config.authKey,
				config.useHttps
			).run();
			System.setProperty(CHECKED_PROPERTY, "true");
			return true;
		} catch (Throwable t) {
			if (handler != null) {
				logger.removeHandler(handler);
				try {
					handler.close();
				} catch (RuntimeException ignored) {
				}
			}
			logger.log(Level.WARNING, "Early update check failed, falling back to the Forge mod", t);
			return false;
		}
	}

	/** Forge 生命周期（preInit / commonSetup）的统一运行入口。 */
	public static void runFromForge(Path gameDir, Path selfJar, String serverIp, int serverPort,
									List<String> ignores, Runnable exit, String authKey, boolean useHttps) {
		Logger logger = Logger.getLogger("Updater");
		try {
			ClientData.attachFileLogger(gameDir, LOG_FILE, logger);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		new Updater(
			logger,
			new InetSocketAddress(serverIp, serverPort),
			selfJar,
			gameDir,
			ignores,
			exit,
			"updater",
			authKey,
			useHttps
		).run();
	}
}
