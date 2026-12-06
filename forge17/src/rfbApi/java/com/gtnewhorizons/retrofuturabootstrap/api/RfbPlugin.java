package com.gtnewhorizons.retrofuturabootstrap.api;

/**
 * 编译期存根：真实接口在 RFB（lwjgl3ify 的 forgePatches jar 里的
 * {@code com.gtnewhorizons.retrofuturabootstrap.api.RfbPlugin}）。
 *
 * <p>这个 source set 只进 compileClasspath，不会打进插件 jar，运行时用的始终是 RFB 自己那份。
 * 签名必须与 {@code javap} 输出一致，改错会在启动时变成 NoSuchMethodError / ClassCastException。</p>
 */
public interface RfbPlugin {
	void onConstruction(PluginContext context);

	RfbClassTransformer[] makeEarlyTransformers();

	RfbClassTransformer[] makeTransformers();
}
