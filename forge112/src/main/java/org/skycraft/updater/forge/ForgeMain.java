package org.skycraft.updater.forge;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.logging.FileHandler;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.fml.common.FMLLog;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.ModContainer;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.relauncher.Side;
import org.apache.logging.log4j.Logger;
import org.skycraft.updater.core.EarlyUpdate;
import org.skycraft.updater.core.Updater;
import org.skycraft.updater.core.data.LegacyConfig;

@Mod(modid = "updater", clientSideOnly = true, dependencies = "before:*")
public final class ForgeMain {
	static {
		// 1.12.2 的 ConfigManager 直接 new File(configDir, name + ".cfg") 后 save()，
		// 不会创建子目录；而它在 new File 之前会 Class.forName 本类，所以在这里建好目录即可。
		try {
			File configRoot = Loader.instance().getConfigDir();
			Path migrated = LegacyConfig.migrate(configRoot.toPath(), "SkyCraftUpdater/updater.cfg", "updater.cfg");
			if (migrated != null) {
				FMLLog.log.info("Updater: migrated legacy config {} to config/SkyCraftUpdater/updater.cfg", migrated);
			}
			File dir = new File(configRoot, "SkyCraftUpdater");
			if (!dir.isDirectory() && !dir.mkdirs()) {
				throw new IOException("Could not create " + dir);
			}
		} catch (Throwable t) {
			FMLLog.log.warn("Updater: could not prepare config directory", t);
		}
	}

	@Mod.EventHandler
	public void preInit(FMLPreInitializationEvent event) {
		Logger logger = event.getModLog();
		ModContainer modContainer = Loader.instance().activeModContainer();

		if (Configs.contactServer) NetworkRegistry.INSTANCE.newChannel("updater");

		if (event.getSide() == Side.SERVER) return;
		if (!Configs.enableUpdate) return;
		if (modContainer == null) return;
		if (Boolean.getBoolean(EarlyUpdate.CHECKED_PROPERTY)) {
			// EarlyLoader 这个 coremod 已经在 mod 发现之前检查过了
			FMLLog.log.info("Update check already performed by the coremod, skipping");
			return;
		}

		File minecraftDir;
		try {
			Field field = Loader.class.getDeclaredField("minecraftDir");
			field.setAccessible(true);
			minecraftDir = (File) field.get(Loader.instance());
		} catch (ReflectiveOperationException e) {
			throw new RuntimeException(e);
		}
		Path clientPath = minecraftDir.toPath();

		// ignores 支持通配符（如 mods/optional-*.jar），这里必须按字符串传：
		// 走 Paths.get 在 Windows 上 '*' 是非法字符，会抛 InvalidPathException 把整份列表丢空
		List<String> ignores = Arrays.asList(Configs.ignores);

		java.util.logging.Logger updaterLogger = java.util.logging.Logger.getLogger("Updater");
		try {
			// 日志统一放 config/SkyCraftUpdater/
			Path logDir = org.skycraft.updater.core.data.ClientData.dir(clientPath);
			Files.createDirectories(logDir);
			FileHandler fileHandler = new FileHandler(logDir.resolve("skycraft-updater.log").toString(), true);
			fileHandler.setFormatter(new SimpleFormatter());
			updaterLogger.addHandler(fileHandler);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		Updater updater = new Updater(
			updaterLogger,
			new InetSocketAddress(Configs.serverIp, Configs.serverPort),
			modContainer.getSource().toPath(),
			clientPath,
			ignores,
			() -> FMLCommonHandler.instance().exitJava(0, true),
			"updater",
			Configs.authKey,
			Configs.useHttps
		);
		updater.run();
	}

	@Config(modid = "updater", name = "SkyCraftUpdater/updater")
	public static class Configs {
		public static boolean enableUpdate = true;

		public static boolean contactServer = true;

		public static String[] ignores = {};

		public static String serverIp = "127.0.0.1";

		@Config.RangeInt(min = 0, max = 0xFFFF)
		public static int serverPort = 80;

		public static String authKey = "";

		public static boolean useHttps = false;
	}
}
