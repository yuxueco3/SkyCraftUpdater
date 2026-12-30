package org.skycraft.updater.core;

import com.google.gson.stream.JsonReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.logging.FileHandler;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.DispatcherType;
import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.ErrorHandler;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.FilterHolder;
import org.eclipse.jetty.servlet.ServletHolder;
import org.eclipse.jetty.util.log.Log;
import org.skycraft.updater.core.protocol.ProtocolHandler;
import org.skycraft.updater.core.protocol.v3.UpdateJsonProvider;

public final class Provider implements Runnable, Closeable {
	private final Logger logger;
	private final Path clientPath;
	private final Path manifestPath;
	private final InetSocketAddress address;
	private final String authKey;
	private Server server;

	public Provider(Logger logger, Path clientPath, Path manifestPath, InetSocketAddress address) {
		this(logger, clientPath, manifestPath, address, "");
	}

	public Provider(Logger logger, Path clientPath, Path manifestPath, InetSocketAddress address, String authKey) {
		this.logger = logger;
		this.clientPath = clientPath;
		this.manifestPath = manifestPath;
		this.address = address;
		this.authKey = UpdateAuth.normalize(authKey);
	}

	public Logger getLogger() {
		return logger;
	}

	public Path getClientPath() {
		return clientPath;
	}

	public Path getManifestPath() {
		return manifestPath;
	}

	@Override
	public void run() {
		logger.log(Level.INFO, "Starting updater provider...");
		if (!precacheManifest()) return;
		if (!precacheHashes()) return;
		if (!startServer()) return;
		logger.log(Level.INFO, "Updater provider successfully started");
	}

	@Override
	public void close() {
		logger.log(Level.INFO, "Stopping updater provider...");
		if (server != null) {
			try {
				if (server.isRunning()) server.stop();
			} catch (Exception e) {
				logger.log(Level.SEVERE, "Could not stop http server", e);
			}
			server = null;
		}
		logger.log(Level.INFO, "Updater provider successfully stopped");
	}

	private boolean precacheManifest() {
		logger.log(Level.INFO, "Precaching provider manifest");
		for (Protocol protocol : Protocol.values()) {
			ProtocolHandler protocolHandler = protocol.getHandler();
			try (JsonReader reader = new JsonReader(new InputStreamReader(Files.newInputStream(manifestPath), StandardCharsets.UTF_8))) {
				if (!protocolHandler.precacheManifest(this, reader)) return false;
			} catch (IOException | IllegalStateException e) {
				logger.log(Level.SEVERE, "Could not load provider manifest", e);
				return false;
			}
		}
		logger.log(Level.INFO, "Manifest successfully precached");
		return true;
	}

	private boolean precacheHashes() {
		logger.log(Level.INFO, "Precaching manifest hashes...");
		for (Protocol protocol : Protocol.values()) {
			if (protocol != Protocol.CURRENT_PROTOCOL) {
				// V1 routes reuse the V2 MD5 cache in ProtocolHandler; hashing both separately
				// would scan the client directory twice at every startup.
				continue;
			}
			ProtocolHandler protocolHandler = protocol.getHandler();
			if (!protocolHandler.precacheHashes(this)) return false;
		}
		logger.log(Level.INFO, "Manifest hashes successfully precached");
		return true;
	}

	private boolean startServer() {
		Log.setLog(new NoLog());
		server = new Server(new InetSocketAddress(
			address.getHostString(),
			address.getPort()
		));
		ServletContextHandler handler = new ServletContextHandler();
		handler.addFilter(new FilterHolder(new Filter() {
			@Override
			public void init(FilterConfig filterConfig) {
			}

			@Override
			public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
				throws IOException, ServletException {
				HttpServletRequest httpRequest = (HttpServletRequest) request;
				HttpServletResponse httpResponse = (HttpServletResponse) response;
				if (!UpdateAuth.matches(authKey, httpRequest.getHeader(UpdateAuth.HEADER))) {
					httpResponse.setHeader("Cache-Control", "no-store");
					httpResponse.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Invalid updater key");
					return;
				}
				chain.doFilter(request, response);
			}

			@Override
			public void destroy() {
			}
		}), "/*", EnumSet.of(DispatcherType.REQUEST));
		handler.setErrorHandler(new ErrorHandler() {
			@Override
			public void doError(String target, Request baseRequest, HttpServletRequest request, HttpServletResponse response) {

			}
		});
		for (Protocol protocol : Protocol.values()) {
			ProtocolHandler protocolHandler = protocol.getHandler();
			handler.addServlet(new ServletHolder(new HttpServlet() {
				@Override
				protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
					protocolHandler.handleManifest(Provider.this, req, resp);
				}
			}), protocolHandler.getProtocolURL("manifest"));
			handler.addServlet(new ServletHolder(new HttpServlet() {
				@Override
				protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
					protocolHandler.handleHashes(Provider.this, req, resp);
				}
			}), protocolHandler.getProtocolURL("hashes"));
			handler.addServlet(new ServletHolder(new HttpServlet() {
				@Override
				protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
					protocolHandler.handleDownload(Provider.this, req, resp);
				}
			}), protocolHandler.getProtocolURL("download"));
		}
		registerUpdateJson(handler);
		server.setHandler(handler);
		try {
			server.start();
		} catch (Exception e) {
			logger.log(Level.SEVERE, "Could not start http server", e);
			return false;
		}
		return true;
	}

	/**
	 * 注册清单式更新（v3）的两个端点：
	 * <ul>
	 *   <li>GET /v3/update.json —— 直接返回 update.json 原文</li>
	 *   <li>GET /v3/file?sha256=xxx —— 按内容寻址下发文件</li>
	 * </ul>
	 * update.json 不存在时返回 404，客户端会自动回退到旧协议。
	 */
	private void registerUpdateJson(ServletContextHandler handler) {
		Path manifestDir = manifestPath.toAbsolutePath().normalize().getParent();
		Path v3Manifest = manifestDir == null ? Paths.get("update.json") : manifestDir.resolve("update.json");
		final UpdateJsonProvider provider = new UpdateJsonProvider(logger, clientPath, v3Manifest);

		handler.addServlet(new ServletHolder(new HttpServlet() {
			@Override
			protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
				byte[] json;
				try {
					json = provider.manifest();
				} catch (IOException | RuntimeException e) {
					logger.log(Level.WARNING, "Cannot serve v3 manifest", e);
					resp.setHeader("Cache-Control", "no-store");
					resp.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "Manifest temporarily unavailable");
					return;
				}
				if (json == null) {
					resp.setHeader("Cache-Control", "no-store");
					resp.sendError(HttpServletResponse.SC_NOT_FOUND);
					return;
				}
				resp.setContentType("application/json; charset=utf-8");
				resp.setHeader("Cache-Control", "no-cache");
				resp.setContentLength(json.length);
				resp.getOutputStream().write(json);
			}
		}), "/v3/update.json");

		handler.addServlet(new ServletHolder(new HttpServlet() {
			@Override
			protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
				String sha256 = req.getParameter("sha256");
				Path path = provider.resolve(sha256);
				if (path == null) {
					resp.sendError(HttpServletResponse.SC_NOT_FOUND);
					return;
				}
				if (!provider.verify(path, sha256)) {
					resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "Manifest is stale, please regenerate update.json");
					return;
				}
				logger.log(Level.INFO, "Sending " + path.getFileName() + " (" + sha256 + ") to client " + req.getRemoteAddr());
				resp.setContentType("application/octet-stream");
				resp.setHeader("X-Content-Sha256", sha256);
				try {
					resp.setContentLengthLong(Files.size(path));
				} catch (IOException ignored) {
				}
				provider.copy(path, resp.getOutputStream());
			}
		}), "/v3/file");
	}

	private static class NoLog implements org.eclipse.jetty.util.log.Logger {
		@Override public String getName() { return "NoLog"; }
		@Override public void warn(String msg, Object... args) { }
		@Override public void warn(Throwable thrown) { }
		@Override public void warn(String msg, Throwable thrown) { }
		@Override public void info(String msg, Object... args) { }
		@Override public void info(Throwable thrown) { }
		@Override public void info(String msg, Throwable thrown) { }
		@Override public boolean isDebugEnabled() { return false; }
		@Override public void setDebugEnabled(boolean enabled) { }
		@Override public void debug(String msg, Object... args) { }
		@Override public void debug(String msg, long value) { }
		@Override public void debug(Throwable thrown) { }
		@Override public void debug(String msg, Throwable thrown) { }
		@Override public org.eclipse.jetty.util.log.Logger getLogger(String name) { return this; }
		@Override public void ignore(Throwable ignored) { }
	}

	public static void main(String[] args) {
		if (args.length < 4) {
			System.err.println("Arguments: <clientPath> <manifestPath> <serverIp> <serverPort> [authKey]");
			return;
		}
		Logger logger = Logger.getLogger("Provider");
		try {
			FileHandler fileHandler = new FileHandler("skycraft-updater-provider.log", true);
			fileHandler.setFormatter(new SimpleFormatter());
			logger.addHandler(fileHandler);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
		Path clientPath;
		try {
			clientPath = Paths.get(args[0]);
		} catch (InvalidPathException e) {
			logger.log(Level.SEVERE, "Invalid client path", e);
			return;
		}
		Path manifestPath;
		try {
			manifestPath = Paths.get(args[1]);
		} catch (InvalidPathException e) {
			logger.log(Level.SEVERE, "Invalid manifest path", e);
			return;
		}
		String serverIp = args[2];
		int serverPort;
		try {
			serverPort = Integer.parseInt(args[3]);
		} catch (NumberFormatException e) {
			logger.log(Level.SEVERE, "Invalid server port", e);
			return;
		}

		Provider provider = new Provider(
			logger,
			clientPath,
			manifestPath,
			new InetSocketAddress(serverIp, serverPort),
			args.length >= 5 ? args[4] : ""
		);
		provider.run();
	}
}
