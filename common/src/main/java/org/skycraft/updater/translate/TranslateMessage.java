package org.skycraft.updater.translate;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public final class TranslateMessage {
	private final String key;
	private final Map<String, String> parameters;

	private TranslateMessage(String key) {
		Objects.requireNonNull(key);
		this.key = key;
		this.parameters = new HashMap<>();
	}

	public static TranslateMessage of(String key) {
		return new TranslateMessage(key);
	}

	public TranslateMessage with(String parameter, Object value) {
		parameters.put(parameter, Objects.toString(value));
		return this;
	}

	public String translate(TranslateManager translateManager) {
		return translateManager.translateKey(java.util.Locale.getDefault().toLanguageTag(), key, parameters);
	}
}
