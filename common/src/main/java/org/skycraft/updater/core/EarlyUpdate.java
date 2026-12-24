package org.skycraft.updater.core;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.skycraft.updater.core.data.ClientData;
import org.skycraft.updater.core.data.EarlyConfig;
import org.skycraft.updater.core.data.LegacyConfig;

/**
 * 在 Forge 起来之前跑一次更新检查的公共入口，供 RFB 插件（1.7.10）与 coremod（1.12.2）、
 * 以及 1.16.5 的 mod 构造函数共用。
 *
 * <p>调用方只负责提供游戏目录、自己的 jar、配置文件名和"怎么退出游戏"；这里负责
 * 迁移旧配置、挂日志、跑 {@link Updater}，并把结果记到 {@value #CHECKED_PROPERTY}，
 * 让 Forge 侧的 {@code ForgeMain} 跳过重复检查。</p>
 *
 * <p>任何异常都必须吞掉：bootstrap 阶段抛出去会让游戏直接启动失败。失败时还要把自己
 * 挂上的 FileHandler 摘掉，否则 Forge 侧再挂同一个日志文件会撞锁。</p>
 */
public final class EarlyUpdate {
	/** 与 Forge 侧共用：置位表示本次启动已经检查过。 */
	public static final String CHECKED_PROPERTY = "skycraft.updater.checked";

	private EarlyUpdate() {
	}

	/**
	 * @param gameDir    客户端实例根目录
	 * @param selfJar    更新器自己的 jar（删旧版本时要跳过它）
	 * @param configName {@code updater.cfg} 或 {@code updater-common.toml}
	 * @param exit       需要重启时怎么退出；bootstrap 阶段游戏还没起来，直接 halt 即可
	 * @param where      日志里用的阶段名，例如 {@code "RFB bootstrap"}
	 * @return true 表示确实跑了一轮检查
	 */
	public static boolean run(Path gameDir, Path selfJar, String configName, Runnable exit, String where) {
		if (gameDir == null || selfJar == null) {
			Logger.getLogger("Updater").log(Level.INFO,
				"Skipping early update check: gameDir=" + gameDir + " selfJar=" + selfJar);
			return false;
		}
		Path configDir = gameDir.resolve("config");
		try {
			LegacyConfig.migrate(configDir, "SkyCraftUpdater/" + configName, configName);
		} catch (IOException e) {
			Logger.getLogger("Updater").log(Level.WARNING, "Could not migrate legacy config", e);
		}

		EarlyConfig config;
		try {
			config = EarlyConfig.load(configDir, configName);
		} catch (IOException | RuntimeException e) {
			Logger.getLogger("Updater").log(Level.WARNING, "Could not read " + configName, e);
			return false;
		}
		if (config == null) {
			// 还没配置过服务端地址，交给 Forge 侧（那边会生成默认配置）
			Logger.getLogger("Updater").log(Level.INFO,
				"No usable " + configName + " for the early check, deferring to the Forge side");
			return false;
		}
		if (!config.enableUpdate) {
			return false;
		}

		Logger logger = Logger.getLogger("Updater");
		FileHandler handler = null;
		try {
			Path logDir = ClientData.dir(gameDir);
			Files.createDirectories(logDir);
			handler = new FileHandler(logDir.resolve("skycraft-updater.log").toString(), true);
			handler.setFormatter(new SimpleFormatter());
			logger.addHandler(handler);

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
					// 关不掉也无所谓，进程还会继续跑
				}
			}
			logger.log(Level.WARNING, "Early update check failed, falling back to the Forge mod", t);
			return false;
		}
	}
}
