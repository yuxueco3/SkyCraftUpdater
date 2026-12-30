package org.skycraft.updater.utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 从 mod jar 里读 modid。
 *
 * <p>1.12.2 及更早用 {@code mcmod.info} 的 {@code "modid"} 字段，1.13+ 改成
 * {@code META-INF/mods.toml} 的 {@code modId}。两种都认，用来判断"两个 jar 是不是
 * 同一个 mod 的不同版本"。读不到（没有元数据文件、不是合法 zip、格式不认识）时返回 null，
 * 调用方应退化为不做版本判定。</p>
 */
public final class ModJarUtils {
	private static final Pattern MODID_JSON = Pattern.compile("\"modid\"\\s*:\\s*\"([^\"]+)\"");
	private static final Pattern MODID_TOML = Pattern.compile("(?m)^\\s*modId\\s*=\\s*\"([^\"]+)\"");
	private static final int MAX_ENTRY_SIZE = 1024 * 512;

	private ModJarUtils() {
	}

	public static String readModId(Path jar) {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			String fromInfo = readEntry(zip, "mcmod.info", MODID_JSON);
			if (fromInfo != null) {
				return fromInfo;
			}
			return readEntry(zip, "META-INF/mods.toml", MODID_TOML);
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private static String readEntry(ZipFile zip, String name, Pattern pattern) throws IOException {
		ZipEntry entry = zip.getEntry(name);
		if (entry == null || entry.isDirectory() || entry.getSize() > MAX_ENTRY_SIZE) {
			return null;
		}
		try (InputStream in = zip.getInputStream(entry)) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			byte[] buffer = new byte[8192];
			int len;
			while ((len = in.read(buffer)) >= 0) {
				out.write(buffer, 0, len);
				if (out.size() > MAX_ENTRY_SIZE) {
					break;
				}
			}
			Matcher matcher = pattern.matcher(new String(out.toByteArray(), StandardCharsets.UTF_8));
			return matcher.find() ? matcher.group(1).trim() : null;
		}
	}
}
