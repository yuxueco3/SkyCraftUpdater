package org.skycraft.updater.translate;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class LanguagePackage {
	private final Map<String, String> translateMap;

	public LanguagePackage(Map<String, String> translateMap) {
		Objects.requireNonNull(translateMap);
		this.translateMap = new HashMap<>(translateMap);
	}

	public static Optional<LanguagePackage> loadLanguagePackage(Logger logger, Reader reader) {
		Map<String, String> translateMap = new HashMap<>();
		try (BufferedReader bufferedReader = new BufferedReader(reader)) {
			String line;
			while ((line = bufferedReader.readLine()) != null) {
				if (line.isEmpty() || line.startsWith("#")) continue;
				int separator = line.indexOf('=');
				if (separator == -1) {
					logger.log(Level.WARNING, "Invalid language file");
					return Optional.empty();
				}
				translateMap.put(line.substring(0, separator), line.substring(separator + 1));
			}
		} catch (IOException e) {
			logger.log(Level.WARNING, "Error occurred while loading language file", e);
			return Optional.empty();
		}
		return Optional.of(new LanguagePackage(translateMap));
	}

	public String translateKey(String key, Map<String, String> parameters) {
		return Optional.ofNullable(translateMap.get(key)).map(message -> {
			for (Map.Entry<String, String> entry : parameters.entrySet()) {
				message = message.replace("%{" + entry.getKey() + "}", entry.getValue());
			}
			return message;
		}).orElse(key);
	}
}