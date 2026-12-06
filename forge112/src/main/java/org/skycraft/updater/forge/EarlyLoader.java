package org.skycraft.updater.forge;

import java.io.File;
import java.nio.file.Path;
import java.util.Map;
import net.minecraftforge.fml.relauncher.IFMLLoadingPlugin;
import net.minecraftforge.fml.skycraft.GameExit;
import org.skycraft.updater.core.EarlyUpdate;

/**
 * 1.12.2 的 coremod：在 mod 发现之前就跑一次更新检查。
 *
 * <p>FML 的执行顺序是 {@code FMLTweaker → discoverCoreMods（读 manifest）→ 排序 →
 * injectIntoClassLoader → injectData() → Loader.loadMods（mod 发现 + 构造 + preInit）}，
 * 所以这里比 {@code before:*} 还要早一整个"mod 扫描"阶段。</p>
 *
 * <p>jar 的 manifest 必须同时写 {@code FMLCorePlugin} 与
 * {@code FMLCorePluginContainsFMLMod: true}：没有后者，这个 jar 会被排除出 mod 发现，
 * {@code @Mod} 就没了。见 {@code build.gradle} 的 {@code manifest { }}。</p>
 */
@IFMLLoadingPlugin.SortingIndex(1)
@IFMLLoadingPlugin.TransformerExclusions({"org.skycraft.updater"})
public final class EarlyLoader implements IFMLLoadingPlugin {
	@Override
	public String[] getASMTransformerClass() {
		return new String[0];
	}

	@Override
	public String getModContainerClass() {
		return null;
	}

	@Override
	public String getSetupClass() {
		return null;
	}

	@Override
	public void injectData(Map<String, Object> data) {
		try {
			Object mcLocation = data.get("mcLocation");
			if (!(mcLocation instanceof File)) {
				return;
			}
			Path gameDir = ((File) mcLocation).toPath();
			Object coremodLocation = data.get("coremodLocation");
			Path selfJar = coremodLocation instanceof File ? ((File) coremodLocation).toPath() : null;
			EarlyUpdate.run(gameDir, selfJar, "updater.cfg", EarlyLoader::exitGame, "FML coremod");
		} catch (Throwable t) {
			// coremod 抛异常会让游戏直接起不来，这里必须兜住
			java.util.logging.Logger.getLogger("Updater")
				.log(java.util.logging.Level.WARNING, "Early coremod check failed", t);
		}
	}

	/**
	 * 1.12.2 装着 {@code FMLSecurityManager}，任何非 {@code net.minecraftforge.fml.} 包发起的
	 * exit/halt 都会抛 {@code ExitTrappedException}——{@code FMLCommonHandler.exitJava} 也拦
	 * （实测：单独用它只会让 main 线程带着异常退出，退出码 1）。所以失败后要从
	 * {@link GameExit} 转一手，原因见那个类。
	 */
	private static void exitGame() {
		try {
			Object handler = Class.forName("net.minecraftforge.fml.common.FMLCommonHandler")
				.getMethod("instance")
				.invoke(null);
			handler.getClass().getMethod("exitJava", int.class, boolean.class).invoke(handler, 0, Boolean.TRUE);
			return;
		} catch (Throwable ignored) {
			// 被 FMLSecurityManager 拦下了，走下面那条
		}
		GameExit.exit(0);
	}

	@Override
	public String getAccessTransformerClass() {
		return null;
	}
}
