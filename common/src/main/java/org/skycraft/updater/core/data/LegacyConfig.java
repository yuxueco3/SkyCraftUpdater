package org.skycraft.updater.core.data;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 老版本把配置文件直接放在 config/ 下（config/updater.cfg），新版本收进了 config/SkyCraftUpdater/。
 * 换了位置却不迁移，玩家的 serverIp/serverPort 会被重置成默认的 127.0.0.1:80，更新器静默连到本机。
 */
public final class LegacyConfig {
	private LegacyConfig() {
	}

	/**
	 * 目标文件不存在时，把第一个存在的旧配置文件复制过去。
	 *
	 * @return 被迁移的旧文件；目标已存在或没有旧文件时返回 {@code null}
	 */
	public static Path migrate(Path configDir, String targetRelative, String... legacyRelatives) throws IOException {
		Path target = configDir.resolve(targetRelative);
		if (Files.isRegularFile(target)) {
			return null;
		}
		for (String legacyRelative : legacyRelatives) {
			Path source = configDir.resolve(legacyRelative);
			if (!Files.isRegularFile(source)) {
				continue;
			}
			Path parent = target.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
			Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
			return source;
		}
		return null;
	}
}
