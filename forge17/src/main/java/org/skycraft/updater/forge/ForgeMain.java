package org.skycraft.updater.forge;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.network.NetworkCheckHandler;
import cpw.mods.fml.common.network.NetworkRegistry;
import cpw.mods.fml.relauncher.Side;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerAdapter;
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
import java.util.Map;
import java.util.logging.FileHandler;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;
import net.minecraftforge.common.config.Configuration;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.skycraft.updater.core.Updater;
import org.skycraft.updater.core.data.LegacyConfig;
import org.skycraft.updater.forge.rfb.UpdaterRfbPlugin;

/**
 * Forge 入口。
 *
 * <p>FML 1.7.10 按 {@code ModSorter} 排好的顺序逐个 mod 派发 preInit，而 modid 是
 * {@code updater}、字母序靠后，实测排在 338 个 mod 的第 324 位，更新检查要等到整合包
 * 加载一分多钟后才执行。</p>
 *
 * <p>{@code dependencies = "before:*"} 会被 {@code ModSorter} 翻译成
 * {@code addEdge(beforeAll, 本 mod)}，从而排到所有 mod 之前。注意这条必须写在
 * {@code mcmod.info} 里：jar 中存在 mcmod.info 时 FML 用它的 dependencies、
 * 忽略 {@code @Mod} 注解上的同名属性。</p>
 */
@Mod(modid = "updater", name = "Updater", dependencies = "before:*")
public final class ForgeMain {
	private static final Logger EARLY_LOG = LogManager.getLogger("Updater");

	@NetworkCheckHandler
	public boolean checkModList(Map<String, String> versions, Side side) {
		return true;
	}

	@Mod.EventHandler
	public void preInit(FMLPreInitializationEvent event) {
		// 配置统一放 config/SkyCraftUpdater/updater.cfg
		File configRoot = event.getModConfigurationDirectory();
		try {
			Path migrated = LegacyConfig.migrate(configRoot.toPath(), "SkyCraftUpdater/updater.cfg", "updater.cfg");
			if (migrated != null) {
				EARLY_LOG.info("Migrated legacy config " + migrated + " to config/SkyCraftUpdater/updater.cfg");
			}
		} catch (IOException e) {
			EARLY_LOG.warn("Could not migrate legacy config", e);
		}
		File configDir = new File(configRoot, "SkyCraftUpdater");
		if (!configDir.isDirectory() && !configDir.mkdirs()) {
			EARLY_LOG.warn("Could not create config directory: " + configDir);
		}
		loadConfigs(new File(configDir, "updater.cfg"));

		if (Configs.contactServer) {
			NetworkRegistry.INSTANCE.newChannel("updater", new UpdaterChannelHandler());
		}

		if (event.getSide() == Side.SERVER) {
			return;
		}
		if (!Configs.enableUpdate) {
			return;
		}
		ModContainer modContainer = Loader.instance().activeModContainer();
		if (modContainer == null) {
			return;
		}
		runUpdate(event.getModLog(), modContainer);
	}

	private static void loadConfigs(File configFile) {
		Configuration configuration = new Configuration(configFile);
		configuration.load();
		Configs.enableUpdate = configuration.getBoolean("enableUpdate", "general", Configs.enableUpdate, "Enable update");
		Configs.contactServer = configuration.getBoolean("contactServer", "general", Configs.contactServer, "Contact server");
		Configs.ignores = configuration.getStringList("ignores", "general", Configs.ignores, "Ignores");
		Configs.serverIp = configuration.getString("serverIp", "general", Configs.serverIp, "Server ip");
		Configs.serverPort = configuration.getInt("serverPort", "general", Configs.serverPort, 0, 0xFFFF, "Server port");
		Configs.authKey = configuration.getString("authKey", "general", Configs.authKey, "Shared key for the updater server");
		Configs.useHttps = configuration.getBoolean("useHttps", "general", Configs.useHttps, "Use HTTPS for the updater server");
		if (configuration.hasChanged()) {
			configuration.save();
		}
	}

	private static void runUpdate(Logger logger, ModContainer modContainer) {
		if (Boolean.getBoolean(UpdaterRfbPlugin.CHECKED_PROPERTY)) {
			// RFB 插件已经在 bootstrap 阶段检查过（并且没有需要打补丁的差异）
			logger.info("Update check already performed by the RFB plugin during bootstrap, skipping");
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

	public static class Configs {
		public static boolean enableUpdate = true;

		public static boolean contactServer = true;

		public static String[] ignores = {};

		public static String serverIp = "127.0.0.1";

		public static int serverPort = 80;

		public static String authKey = "";

		public static boolean useHttps = false;
	}

	@ChannelHandler.Sharable
	public static class UpdaterChannelHandler extends ChannelHandlerAdapter {

	}
}
