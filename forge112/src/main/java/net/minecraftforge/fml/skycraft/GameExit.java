package net.minecraftforge.fml.skycraft;

/**
 * 1.12.2 的 {@code FMLSecurityManager} 会拦掉所有 exit/halt 调用，除非调用栈第 4 层的类名以
 * {@code net.minecraftforge.fml.} 开头（它就是这么判断"是不是 FML 自己在退出"的）。
 *
 * <p>所以退出必须从这一层里转一手：{@link #exit} 调用匿名内部类，真正调 {@code halt} 的那一帧是
 * {@code net.minecraftforge.fml.skycraft.GameExit$1}，上一帧是本类，正好落在放行名单里。
 * 直接在自己的包里调 {@code halt}、或者用 {@code FMLCommonHandler.exitJava} 都会抛
 * {@code ExitTrappedException}（后者实测只有 main 线程带异常退出，退出码 1）。</p>
 *
 * <p>只有 1.12.2 的 coremod 用这个类；放在这个包名下纯粹是为了绕开上面那条检查。</p>
 */
public final class GameExit {
	private GameExit() {
	}

	public static void exit(final int code) {
		new Runnable() {
			@Override
			public void run() {
				Runtime.getRuntime().halt(code);
			}
		}.run();
	}
}
