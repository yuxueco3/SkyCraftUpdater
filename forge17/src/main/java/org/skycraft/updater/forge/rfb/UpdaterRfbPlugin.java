package org.skycraft.updater.forge.rfb;

import com.gtnewhorizons.retrofuturabootstrap.api.PluginContext;
import com.gtnewhorizons.retrofuturabootstrap.api.RfbApi;
import com.gtnewhorizons.retrofuturabootstrap.api.RfbClassTransformer;
import com.gtnewhorizons.retrofuturabootstrap.api.RfbPlugin;
import com.gtnewhorizons.retrofuturabootstrap.api.RetroFuturaBootstrap;
import java.io.IOException;
import java.net.URL;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipFile;
import org.skycraft.updater.core.EarlyUpdate;

/**
 * RFB（RetroFuturaBootstrap）插件：在 mod 扫描之前就跑一次更新检查。
 *
 * <p>{@code before:*} 只能排到 FML 的 mod 之前，但 RFB 插件在 bootstrap 阶段就执行，
 * 比 falsepatternlib / gtnhlib / hodgepodge 这些还要早，能把「检查 + 打补丁 + 重启」
 * 提前到玩家还没看到加载界面的时刻。</p>
 *
 * <p>这个阶段没有 Forge、没有 log4j、也不能用 {@code FMLCommonHandler.exitJava}，
 * 所以退出用 {@link Runtime#halt(int)}；具体的检查流程在 {@link EarlyUpdate} 里。</p>
 */
public final class UpdaterRfbPlugin implements RfbPlugin {
	/** RFB 侧已经检查过一轮，Forge 侧的 ForgeMain 据此跳过重复检查。 */
	public static final String CHECKED_PROPERTY = "skycraft.updater.checked";

	/** 同时也是 {@code META-INF/rfb-plugin/} 下的文件名：ID 必须匹配 {@code [a-z0-9-]+}。 */
	private static final String PLUGIN_ID = "skycraftupdater";

	@Override
	public void onConstruction(PluginContext context) {
		try {
			Path gameDir = gameDirectory();
			if (gameDir == null) {
				return;
			}
			EarlyUpdate.run(gameDir, ownJar(gameDir), "updater.cfg",
				() -> Runtime.getRuntime().halt(0), "RFB bootstrap");
		} catch (Throwable t) {
			// 插件抛异常会让游戏直接启动失败，这里必须兜住
			Logger.getLogger("Updater").log(Level.WARNING, "RFB plugin failed", t);
		}
	}

	@Override
	public RfbClassTransformer[] makeEarlyTransformers() {
		return new RfbClassTransformer[0];
	}

	@Override
	public RfbClassTransformer[] makeTransformers() {
		return new RfbClassTransformer[0];
	}

	private static Path gameDirectory() {
		try {
			RfbApi api = RetroFuturaBootstrap.API;
			if (api != null && api.gameDirectory() != null) {
				return api.gameDirectory().toAbsolutePath().normalize();
			}
		} catch (Throwable ignored) {
			// API 还没初始化时退回 user.dir（RFB 在没给 --gameDir 时也是这么做的）
		}
		String dir = System.getProperty("user.dir");
		return dir == null ? null : Paths.get(dir).toAbsolutePath().normalize();
	}

	/** 更新器自己的 jar：优先用类的 CodeSource，取不到就在 mods/ 里按插件描述符找。 */
	private static Path ownJar(Path gameDir) {
		try {
			CodeSource source = UpdaterRfbPlugin.class.getProtectionDomain().getCodeSource();
			URL location = source == null ? null : source.getLocation();
			if (location != null && "file".equals(location.getProtocol())) {
				Path path = Paths.get(location.toURI());
				if (Files.isRegularFile(path)) {
					return path;
				}
			}
		} catch (Throwable ignored) {
			// 落到下面的扫描
		}
		Path mods = gameDir.resolve("mods");
		if (!Files.isDirectory(mods)) {
			return null;
		}
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(mods, "*.jar")) {
			for (Path path : stream) {
				try (ZipFile zip = new ZipFile(path.toFile())) {
					if (zip.getEntry("META-INF/rfb-plugin/" + PLUGIN_ID + ".properties") != null) {
						return path;
					}
				} catch (IOException ignored) {
					// 损坏的 jar 跳过
				}
			}
		} catch (IOException ignored) {
			// 读不了目录就没法定位
		}
		return null;
	}
}
