package org.skycraft.updater.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.logging.ConsoleHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.skycraft.updater.core.data.ManifestGenerator;

/**
 * 命令行入口：扫描客户端目录并生成 update.json。
 *
 * <pre>
 * java -cp Updater-1.7.10-3.1.0.jar org.skycraft.updater.core.Generate &lt;clientDir&gt; &lt;update.json&gt; [rulesFile] [-v]
 * </pre>
 *
 * 不给 rulesFile 时使用内置默认规则（mods/config/shaderpacks/resourcepacks），
 * 并在 update.json 所在目录查找 update-rules.json。
 */
public final class Generate {
	private Generate() {
	}

	public static void main(String[] args) {
		if (args.length < 2) {
			System.err.println("Usage: Generate <clientDir> <update.json> [rulesFile] [-v]");
			System.err.println("  rulesFile defaults to update-rules.json next to update.json");
			System.exit(2);
		}

		boolean verbose = false;
		for (String arg : args) {
			if ("-v".equals(arg) || "--verbose".equals(arg)) {
				verbose = true;
			}
		}

		Logger logger = Logger.getLogger("Generate");
		logger.setUseParentHandlers(false);
		ConsoleHandler handler = new ConsoleHandler();
		handler.setFormatter(new SimpleFormatter());
		handler.setLevel(Level.ALL);
		logger.addHandler(handler);
		logger.setLevel(verbose ? Level.ALL : Level.INFO);

		Path root = Paths.get(args[0]);
		Path out = Paths.get(args[1]);
		Path rulesPath = args.length >= 3 && !args[2].startsWith("-")
			? Paths.get(args[2])
			: out.toAbsolutePath().getParent().resolve(ManifestGenerator.DEFAULT_RULES_FILE);

		try {
			ManifestGenerator.Rules rules;
			if (Files.isRegularFile(rulesPath)) {
				rules = ManifestGenerator.Rules.parse(Files.readAllBytes(rulesPath));
				logger.log(Level.INFO, "Using rules " + rulesPath);
			} else {
				rules = ManifestGenerator.Rules.defaults();
				logger.log(Level.INFO, "Rules file not found (" + rulesPath + "), using defaults");
			}
			ManifestGenerator.generate(logger, root, out, rules, verbose);
		} catch (IOException e) {
			logger.log(Level.SEVERE, "Generation failed: " + e.getMessage());
			System.exit(1);
		}
	}
}
