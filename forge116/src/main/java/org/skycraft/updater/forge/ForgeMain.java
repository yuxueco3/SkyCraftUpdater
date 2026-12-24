package org.skycraft.updater.forge;

import io.netty.buffer.Unpooled;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.FileHandler;
import java.util.logging.SimpleFormatter;
import java.util.stream.Collectors;
import net.minecraft.network.IPacket;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.moddiscovery.ModFileInfo;
import net.minecraftforge.fml.network.ICustomPacket;
import net.minecraftforge.fml.network.NetworkDirection;
import net.minecraftforge.forgespi.language.IModFileInfo;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.skycraft.updater.core.EarlyUpdate;
import org.skycraft.updater.core.Updater;
import org.skycraft.updater.core.data.LegacyConfig;

@Mod("updater")
public final class ForgeMain {
	public static final Logger LOGGER = LogManager.getLogger();

	public static final ForgeConfigSpec CONFIG;
	public static final ForgeConfigSpec.BooleanValue CONFIG_ENABLE_UPDATE;
	public static final ForgeConfigSpec.BooleanValue CONFIG_CONTACT_SERVER;
	public static final ForgeConfigSpec.ConfigValue<List<? extends String>> CONFIG_IGNORES;
	public static final ForgeConfigSpec.ConfigValue<String> CONFIG_SERVER_IP;
	public static final ForgeConfigSpec.IntValue CONFIG_SERVER_PORT;
	public static final ForgeConfigSpec.ConfigValue<String> CONFIG_AUTH_KEY;
	public static final ForgeConfigSpec.BooleanValue CONFIG_USE_HTTPS;

	static {
		ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

		builder.push("general");
		CONFIG_ENABLE_UPDATE = builder.define("enableUpdate", true);
		CONFIG_CONTACT_SERVER = builder.define("contactServer", true);
		CONFIG_IGNORES = builder.defineListAllowEmpty(Collections.singletonList("ignores"), ArrayList::new, String.class::isInstance);
		CONFIG_SERVER_IP = builder.define("serverIp", "127.0.0.1");
		CONFIG_SERVER_PORT = builder.defineInRange("serverPort", 80, 0, 0xFFFF);
		CONFIG_AUTH_KEY = builder.define("authKey", "");
		CONFIG_USE_HTTPS = builder.define("useHttps", false);
		builder.pop();

		CONFIG = builder.build();
	}

	public ForgeMain() {
		FMLJavaModLoadingContext.get().getModEventBus().addListener(this::commonSetup);
		// 1.16.5 的 ConfigFileTypeHandler 直接写到 CONFIGDIR/文件名，不会建子目录
		try {
			Path configDir = FMLPaths.CONFIGDIR.get();
			Path migrated = LegacyConfig.migrate(configDir, "SkyCraftUpdater/updater-common.toml", "updater-common.toml");
			if (migrated != null) {
				LOGGER.info("Migrated legacy config {} to config/SkyCraftUpdater/updater-common.toml", migrated);
			}
			Files.createDirectories(configDir.resolve("SkyCraftUpdater"));
		} catch (IOException e) {
			LOGGER.warn("Could not prepare config directory", e);
		}
		ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, CONFIG, "SkyCraftUpdater/updater-common.toml");
		MinecraftForge.EVENT_BUS.addListener(this::playerLogin);

		// Forge 的配置要等 CONSTRUCT/CREATE_REGISTRIES/LOAD_REGISTRIES 之后才加载
		// （ModLoader.loadMods 开头才调 ConfigTracker.loadConfigs），所以这里自己读 TOML，
		// 把检查提前到 mod 构造期，省掉整个注册流程的时间。
		earlyCheck();
	}

	private void earlyCheck() {
		try {
			IModFileInfo fileInfo = ModLoadingContext.get().getActiveContainer().getModInfo().getOwningFile();
			if (!(fileInfo instanceof ModFileInfo)) {
				LOGGER.info("Skipping early update check: owning file is {}",
					fileInfo == null ? "null" : fileInfo.getClass().getName());
				return;
			}
			Path self = ((ModFileInfo) fileInfo).getFile().getFilePath();
			LOGGER.info("Running early update check during mod construction (self={}, gameDir={})",
				self, FMLPaths.GAMEDIR.get());
			EarlyUpdate.run(FMLPaths.GAMEDIR.get(), self,
				"updater-common.toml", () -> Runtime.getRuntime().halt(0), "FML mod construction");
		} catch (Throwable t) {
			// 提前检查失败不影响游戏，commonSetup 里还有一次
			LOGGER.warn("Early update check during mod construction failed", t);
		}
	}

	private void commonSetup(FMLCommonSetupEvent event) {
		if (Boolean.getBoolean(EarlyUpdate.CHECKED_PROPERTY)) {
			LOGGER.info("Update check already performed during mod construction, skipping");
			return;
		}
		if (!CONFIG_ENABLE_UPDATE.get()) return;
		IModFileInfo imodFileInfo = ModLoadingContext.get().getActiveContainer().getModInfo().getOwningFile();
		if (!(imodFileInfo instanceof ModFileInfo)) return;
		ModFileInfo modFileInfo = (ModFileInfo) imodFileInfo;

		// ignores 支持通配符（如 mods/optional-*.jar），这里必须按字符串传：
		// 走 Paths.get 在 Windows 上 '*' 是非法字符，会抛 InvalidPathException 把整份列表丢空
		List<String> ignores = new ArrayList<>(CONFIG_IGNORES.get());

		java.util.logging.Logger updaterLogger = java.util.logging.Logger.getLogger("Updater");
		try {
			// 日志统一放 config/SkyCraftUpdater/
			Path logDir = org.skycraft.updater.core.data.ClientData.dir(FMLPaths.GAMEDIR.get());
			Files.createDirectories(logDir);
			FileHandler fileHandler = new FileHandler(logDir.resolve("skycraft-updater.log").toString(), true);
			fileHandler.setFormatter(new SimpleFormatter());
			updaterLogger.addHandler(fileHandler);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		Updater updater = new Updater(
			updaterLogger,
			new InetSocketAddress(CONFIG_SERVER_IP.get(), CONFIG_SERVER_PORT.get()),
			modFileInfo.getFile().getFilePath(),
			FMLPaths.GAMEDIR.get(),
			ignores,
			() -> System.exit(0),
			"updater",
			CONFIG_AUTH_KEY.get(),
			CONFIG_USE_HTTPS.get()
		);
		updater.run();
	}

	private void playerLogin(ClientPlayerNetworkEvent.LoggedInEvent event) {
		if (!CONFIG_CONTACT_SERVER.get()) return;
		PacketBuffer pb = new PacketBuffer(Unpooled.buffer());
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		try {
			bos.write("updater".getBytes(StandardCharsets.UTF_8));
			bos.write(0);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		pb.writeBytes(bos.toByteArray());
		ICustomPacket<IPacket<?>> iPacketICustomPacket = NetworkDirection.PLAY_TO_SERVER.buildPacket(Pair.of(pb, 0), new ResourceLocation("minecraft:register"));
		event.getNetworkManager().send(iPacketICustomPacket.getThis());
	}
}
