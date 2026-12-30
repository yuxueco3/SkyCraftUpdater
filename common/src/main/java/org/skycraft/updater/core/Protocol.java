package org.skycraft.updater.core;

import java.util.EnumMap;
import java.util.Map;
import org.skycraft.updater.core.protocol.ProtocolHandler;

public enum Protocol {
	V1(null, false),
	V2("v2", true);

	public static final Protocol CURRENT_PROTOCOL = V2;

	private static final Map<Protocol, ProtocolHandler> HANDLERS = new EnumMap<>(Protocol.class);
	static {
		for (Protocol protocol : values()) {
			HANDLERS.put(protocol, new ProtocolHandler(protocol, protocol.urlPrefix, protocol.includeIgnoreClient));
		}
	}

	private final String urlPrefix;
	private final boolean includeIgnoreClient;

	Protocol(String urlPrefix, boolean includeIgnoreClient) {
		this.urlPrefix = urlPrefix;
		this.includeIgnoreClient = includeIgnoreClient;
	}

	public ProtocolHandler getHandler() {
		return HANDLERS.get(this);
	}
}
