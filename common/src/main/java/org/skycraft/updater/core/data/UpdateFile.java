package org.skycraft.updater.core.data;

/**
 * 清单（update.json）中的单个文件条目。
 *
 * <p>path 始终是相对游戏目录的路径，使用 / 分隔；sha256 为小写十六进制。</p>
 */
public final class UpdateFile {
	private final String path;
	private final String sha256;
	private final long size;
	private final boolean optional;
	private final String modid;

	public UpdateFile(String path, String sha256, long size, boolean optional) {
		this(path, sha256, size, optional, null);
	}

	public UpdateFile(String path, String sha256, long size, boolean optional, String modid) {
		this.path = path;
		this.sha256 = sha256;
		this.size = size;
		this.optional = optional;
		this.modid = modid;
	}

	public String getPath() {
		return path;
	}

	public String getSha256() {
		return sha256;
	}

	public long getSize() {
		return size;
	}

	public boolean isOptional() {
		return optional;
	}

	/** jar 的 modid（来自 mcmod.info）；未知为 null。 */
	public String getModid() {
		return modid;
	}

	@Override
	public String toString() {
		return path + " (" + sha256 + ", " + size + " bytes)";
	}
}
