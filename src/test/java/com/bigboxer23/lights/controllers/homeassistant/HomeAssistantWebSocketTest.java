package com.bigboxer23.lights.controllers.homeassistant;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class HomeAssistantWebSocketTest {

	@Test
	void toWebSocketUrl() {
		assertEquals(
				"wss://ha.example.com/api/websocket", HomeAssistantWebSocket.toWebSocketUrl("https://ha.example.com"));
		assertEquals(
				"ws://192.168.0.5:8123/api/websocket",
				HomeAssistantWebSocket.toWebSocketUrl("http://192.168.0.5:8123/"));
	}
}
