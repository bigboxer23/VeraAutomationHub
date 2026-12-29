package com.bigboxer23.lights.controllers.homeassistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;

/**
 * Minimal client for Home Assistant's websocket API. Some things (like the device registry) are only
 * reachable over the websocket, not REST. Open one per unit of work and close it when done; calls
 * are sent one at a time and each waits for its result.
 */
@Slf4j
public class HomeAssistantWebSocket implements AutoCloseable {
	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	private final ObjectMapper objectMapper = new ObjectMapper();

	private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

	private final CompletableFuture<Void> authenticated = new CompletableFuture<>();

	private final AtomicInteger nextId = new AtomicInteger();

	private final String token;

	private final WebSocket webSocket;

	private HomeAssistantWebSocket(String homeAssistantUrl, String token) throws IOException {
		this.token = token;
		try {
			webSocket = HttpClient.newBuilder()
					.connectTimeout(TIMEOUT)
					.build()
					.newWebSocketBuilder()
					.buildAsync(URI.create(toWebSocketUrl(homeAssistantUrl)), new Listener())
					.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
			authenticated.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted connecting to home assistant websocket", e);
		} catch (ExecutionException | TimeoutException e) {
			throw new IOException("failed connecting to home assistant websocket", e);
		}
	}

	/** Connect and authenticate. */
	public static HomeAssistantWebSocket connect(String homeAssistantUrl, String token) throws IOException {
		return new HomeAssistantWebSocket(homeAssistantUrl, token);
	}

	static String toWebSocketUrl(String homeAssistantUrl) {
		String base = homeAssistantUrl.endsWith("/")
				? homeAssistantUrl.substring(0, homeAssistantUrl.length() - 1)
				: homeAssistantUrl;
		return base.replaceFirst("^http", "ws") + "/api/websocket";
	}

	/**
	 * Send a command and wait for its result.
	 *
	 * @param type the websocket command type (e.g. "config/device_registry/list")
	 * @param fields any other fields the command takes
	 * @return the "result" node of a successful response
	 * @throws IOException if the call fails, times out, or home assistant reports an error
	 */
	public JsonNode call(String type, Map<String, Object> fields) throws IOException {
		int id = nextId.incrementAndGet();
		ObjectNode message = objectMapper.valueToTree(fields);
		message.put("id", id);
		message.put("type", type);
		CompletableFuture<JsonNode> response = new CompletableFuture<>();
		pending.put(id, response);
		try {
			webSocket
					.sendText(objectMapper.writeValueAsString(message), true)
					.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
			JsonNode result = response.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
			if (!result.path("success").asBoolean()) {
				throw new IOException(type + " failed: " + result.path("error"));
			}
			return result.path("result");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted waiting on " + type, e);
		} catch (ExecutionException | TimeoutException e) {
			throw new IOException("failed waiting on " + type, e);
		} finally {
			pending.remove(id);
		}
	}

	@Override
	public void close() {
		webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done");
	}

	private void handle(WebSocket socket, String text) {
		JsonNode message;
		try {
			message = objectMapper.readTree(text);
		} catch (IOException e) {
			log.warn("unparseable home assistant websocket message", e);
			return;
		}
		switch (message.path("type").asText()) {
			case "auth_required" ->
				socket.sendText(
						objectMapper
								.createObjectNode()
								.put("type", "auth")
								.put("access_token", token)
								.toString(),
						true);
			case "auth_ok" -> authenticated.complete(null);
			case "auth_invalid" ->
				authenticated.completeExceptionally(
						new IOException("home assistant rejected the token: " + message.path("message")));
			case "result" -> {
				CompletableFuture<JsonNode> response =
						pending.get(message.path("id").asInt());
				if (response != null) {
					response.complete(message);
				}
			}
			default -> {}
		}
	}

	private void failAll(Throwable error) {
		authenticated.completeExceptionally(error);
		pending.values().forEach(response -> response.completeExceptionally(error));
	}

	private class Listener implements WebSocket.Listener {
		private final StringBuilder buffer = new StringBuilder();

		@Override
		public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
			buffer.append(data);
			if (last) {
				String text = buffer.toString();
				buffer.setLength(0);
				handle(socket, text);
			}
			socket.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
			failAll(new IOException("home assistant websocket closed: " + statusCode + " " + reason));
			return null;
		}

		@Override
		public void onError(WebSocket socket, Throwable error) {
			failAll(error);
		}
	}
}
