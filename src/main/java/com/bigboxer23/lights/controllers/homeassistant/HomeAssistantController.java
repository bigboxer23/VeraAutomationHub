package com.bigboxer23.lights.controllers.homeassistant;

import com.bigboxer23.lights.data.HomeAssistantEntity;
import com.bigboxer23.utils.http.OkHttpCallback;
import com.bigboxer23.utils.http.OkHttpUtil;
import com.bigboxer23.utils.logging.LoggingContextBuilder;
import com.bigboxer23.utils.logging.WrappingCloseable;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Controller to interact with Home Assistant REST API */
@Slf4j
@Component
public class HomeAssistantController {

	@Value("${homeAssistantUrl}")
	private String homeAssistantUrl;

	@Value("${homeAssistantToken}")
	private String homeAssistantToken;

	private static final String SERVICES_ENDPOINT = "/api/services/";
	private static final String STATES_ENDPOINT = "/api/states";
	private static final String INPUT_BOOLEAN_DOMAIN = "input_boolean";
	private static final String TURN_ON_SERVICE = "turn_on";
	private static final String TURN_OFF_SERVICE = "turn_off";
	private static final String OPEN_COVER_SERVICE = "open_cover";
	private static final String CLOSE_COVER_SERVICE = "close_cover";

	private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());

	/**
	 * Turn on a boolean input in Home Assistant
	 *
	 * @param entityId the entity ID of the input_boolean (e.g., "my_boolean_input")
	 */
	public void turnOn(String entityId) {
		callService(TURN_ON_SERVICE, entityId);
	}

	/**
	 * Turn off a boolean input in Home Assistant
	 *
	 * @param entityId the entity ID of the input_boolean (e.g., "my_boolean_input")
	 */
	public void turnOff(String entityId) {
		callService(TURN_OFF_SERVICE, entityId);
	}

	/**
	 * Toggle a boolean input based on the provided state
	 *
	 * @param entityId the entity ID of the input_boolean
	 * @param turnOn true to turn on, false to turn off
	 */
	public void setState(String entityId, boolean turnOn) {
		if (turnOn) {
			turnOn(entityId);
		} else {
			turnOff(entityId);
		}
	}

	/**
	 * Get all entity states from Home Assistant
	 *
	 * @return List of all Home Assistant entities, or empty list if request fails
	 */
	public List<HomeAssistantEntity> getAllStates() {
		String url = homeAssistantUrl + STATES_ENDPOINT;
		log.debug("Fetching all states from Home Assistant: {}", url);

		try (WrappingCloseable c = LoggingContextBuilder.create().addTraceId().build()) {
			Response response = OkHttpUtil.getSynchronous(url, builder -> {
				builder.addHeader("Authorization", "Bearer " + homeAssistantToken)
						.addHeader("Content-Type", "application/json");
				return builder;
			});

			if (!response.isSuccessful()) {
				log.warn("Failed to fetch states from Home Assistant. Response: {}", response.code());
				return Collections.emptyList();
			}
			String responseBody = response.body().string();
			List<HomeAssistantEntity> entities = objectMapper.readValue(responseBody, new TypeReference<>() {});
			log.debug("Successfully retrieved {} entities from Home Assistant", entities.size());
			return entities;
		} catch (IOException e) {
			log.error("Error fetching states from Home Assistant", e);
			return Collections.emptyList();
		}
	}

	/**
	 * Get a specific entity state by entity ID
	 *
	 * @param entityId the full entity ID (e.g., "sensor.temperature")
	 * @return Optional containing the entity if found
	 */
	public Optional<HomeAssistantEntity> getEntityState(String entityId) {
		return getAllStates().stream()
				.filter(entity -> entityId.equals(entity.getEntityId()))
				.findFirst();
	}

	/**
	 * Get several entity states in a single fetch. Home Assistant already polls these devices, so
	 * reading from here avoids hitting the underlying vendor APIs (and their rate limits).
	 *
	 * @param entityIds the full entity IDs to look up
	 * @return map of entity ID to entity, missing entities are simply absent from the map
	 */
	public Map<String, HomeAssistantEntity> getEntityStates(Collection<String> entityIds) {
		if (entityIds == null || entityIds.isEmpty()) {
			return Collections.emptyMap();
		}
		Set<String> requested = new HashSet<>(entityIds);
		return getAllStates().stream()
				.filter(entity -> requested.contains(entity.getEntityId()))
				.collect(Collectors.toMap(HomeAssistantEntity::getEntityId, entity -> entity, (a, b) -> a));
	}

	/**
	 * Turn an entity on or off and wait for home assistant to confirm it accepted the call. Unlike
	 * {@link #setState(String, boolean)} this reports failure back to the caller, so it suits
	 * anything that needs to know whether the device actually got the command.
	 *
	 * @param entityId the full entity ID (e.g., "switch.bm_humidifier")
	 * @param turnOn true to turn on, false to turn off
	 * @return true when home assistant accepted the service call
	 */
	public boolean setStateSynchronous(String entityId, boolean turnOn) {
		return callServiceSynchronous(entityId, turnOn ? TURN_ON_SERVICE : TURN_OFF_SERVICE);
	}

	/**
	 * Open or close a cover (curtain, shade) and wait for home assistant to confirm it accepted the
	 * call. Covers have no turn_on/turn_off, so they need their own services.
	 *
	 * @param entityId the full entity ID (e.g., "cover.curtain_131e")
	 * @param open true to open, false to close
	 * @return true when home assistant accepted the service call
	 */
	public boolean setCoverSynchronous(String entityId, boolean open) {
		return callServiceSynchronous(entityId, open ? OPEN_COVER_SERVICE : CLOSE_COVER_SERVICE);
	}

	private boolean callServiceSynchronous(String entityId, String service) {
		String qualifiedEntityId = qualifyEntityId(entityId);
		String url = homeAssistantUrl + SERVICES_ENDPOINT + domainOf(qualifiedEntityId) + "/" + service;

		log.info("Calling Home Assistant service: {} for entity: {}", service, qualifiedEntityId);
		try (Response response = OkHttpUtil.postSynchronous(url, servicePayload(qualifiedEntityId), builder -> {
			builder.addHeader("Authorization", "Bearer " + homeAssistantToken)
					.addHeader("Content-Type", "application/json");
			return builder;
		})) {
			if (!response.isSuccessful()) {
				log.warn(
						"Home Assistant rejected {} for {}. Response: {}", service, qualifiedEntityId, response.code());
				return false;
			}
			return true;
		} catch (IOException e) {
			log.error("Error calling " + service + " for " + qualifiedEntityId, e);
			return false;
		}
	}

	private void callService(String service, String entityId) {
		String qualifiedEntityId = qualifyEntityId(entityId);
		String url = homeAssistantUrl + SERVICES_ENDPOINT + domainOf(qualifiedEntityId) + "/" + service;

		log.info("Calling Home Assistant service: {} for entity: {}", service, qualifiedEntityId);

		OkHttpUtil.post(url, new OkHttpCallback(), builder -> {
			builder.post(servicePayload(qualifiedEntityId))
					.addHeader("Authorization", "Bearer " + homeAssistantToken)
					.addHeader("Content-Type", "application/json");
			return builder;
		});
	}

	private RequestBody servicePayload(String qualifiedEntityId) {
		return RequestBody.create(
				String.format("{\"entity_id\": \"%s\"}", qualifiedEntityId).getBytes(StandardCharsets.UTF_8));
	}

	/** Bare names stay input_booleans so existing callers keep working */
	private String qualifyEntityId(String entityId) {
		return entityId.contains(".") ? entityId : INPUT_BOOLEAN_DOMAIN + "." + entityId;
	}

	private String domainOf(String qualifiedEntityId) {
		return qualifiedEntityId.substring(0, qualifiedEntityId.indexOf('.'));
	}
}
