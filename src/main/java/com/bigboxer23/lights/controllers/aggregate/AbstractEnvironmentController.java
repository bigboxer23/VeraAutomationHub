package com.bigboxer23.lights.controllers.aggregate;

import com.bigboxer23.lights.controllers.EmailController;
import com.bigboxer23.lights.controllers.homeassistant.HomeAssistantController;
import com.bigboxer23.lights.controllers.switchbot.SwitchBotController;
import com.bigboxer23.lights.data.HomeAssistantEntity;
import com.bigboxer23.switch_bot.IDeviceCommands;
import com.bigboxer23.switch_bot.data.Device;
import com.bigboxer23.utils.file.FilePersistedBoolean;
import com.bigboxer23.utils.logging.LoggingContextBuilder;
import com.google.gson.GsonBuilder;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

/** */
@Slf4j
public abstract class AbstractEnvironmentController {
	private final SwitchBotController switchBotController;

	private final HomeAssistantController homeAssistantController;

	private final EmailController emailController;

	private final FilePersistedBoolean disabled;

	private final EnvironmentCluster cluster;

	private static final int OUT_OF_WATER_WATTAGE = 5;

	public AbstractEnvironmentController(
			SwitchBotController controller, EmailController emailController, String heaterMap) {
		this(controller, null, emailController, heaterMap);
	}

	public AbstractEnvironmentController(
			SwitchBotController controller,
			HomeAssistantController homeAssistantController,
			EmailController emailController,
			String heaterMap) {
		switchBotController = controller;
		this.homeAssistantController = homeAssistantController;
		this.emailController = emailController;
		cluster = new GsonBuilder().create().fromJson(heaterMap, EnvironmentCluster.class);
		disabled = new FilePersistedBoolean("AbstractEnvironmentController" + cluster.getIdentifier());
	}

	public abstract float getEnvironmentValue(String identifier, String deviceId, SwitchBotController controller)
			throws IOException;

	public void run() throws IOException {
		if (disabled.get()) {
			return;
		}
		boolean useHomeAssistant = useHomeAssistant();
		EnvironmentReading reading = useHomeAssistant ? readFromHomeAssistant() : readFromSwitchBot();
		if (reading == null) {
			log.warn("no usable readings for {}, skipping run", getIdentifier());
			return;
		}
		apply(reading, useHomeAssistant);
	}

	private boolean useHomeAssistant() {
		if (!cluster.usesHomeAssistant()) {
			return false;
		}
		if (homeAssistantController == null) {
			log.warn(
					"{} configured for home assistant but no controller was supplied, falling back to switchbot",
					cluster.getIdentifier());
			return false;
		}
		return true;
	}

	private EnvironmentReading readFromSwitchBot() throws IOException {
		OptionalDouble average = cluster.getEnvironmentDevices().stream()
				.map(deviceId -> {
					try {
						return getEnvironmentValue("Get env", deviceId, switchBotController);
					} catch (IOException e) {
						log.error("AbstractEnvironmentController: ", e);
					}
					return -1f;
				})
				.filter(temperature -> temperature > 0)
				.mapToInt(Float::intValue)
				.average();
		if (average.isEmpty()) {
			return null;
		}
		Device device = switchBotController.getDeviceStatus(cluster.getSwitchId());
		return new EnvironmentReading(average.getAsDouble(), device.isPowerOn(), device.getWatts());
	}

	/**
	 * Read the same values home assistant already polls for us. Everything comes back in a single
	 * fetch so a run costs one call rather than one per device against the switchbot api.
	 */
	private EnvironmentReading readFromHomeAssistant() {
		List<String> entityIds = new ArrayList<>(cluster.getEnvironmentEntities());
		entityIds.add(cluster.getSwitchEntity());
		if (StringUtils.isNotBlank(cluster.getSwitchPowerEntity())) {
			entityIds.add(cluster.getSwitchPowerEntity());
		}
		Map<String, HomeAssistantEntity> entities = homeAssistantController.getEntityStates(entityIds);

		OptionalDouble average = cluster.getEnvironmentEntities().stream()
				.map(entities::get)
				.filter(Objects::nonNull)
				.map(HomeAssistantEntity::getStateAsFloat)
				.filter(value -> value != null && value > 0)
				.mapToInt(Float::intValue)
				.average();
		if (average.isEmpty()) {
			log.warn("no numeric readings from home assistant for {}", cluster.getEnvironmentEntities());
			return null;
		}
		HomeAssistantEntity switchEntity = entities.get(cluster.getSwitchEntity());
		String switchState = switchEntity != null ? switchEntity.getState() : null;
		if (!"on".equalsIgnoreCase(switchState) && !"off".equalsIgnoreCase(switchState)) {
			log.warn(
					"{} is not reporting a usable state from home assistant: {}",
					cluster.getSwitchEntity(),
					switchState);
			return null;
		}
		HomeAssistantEntity powerEntity = entities.get(cluster.getSwitchPowerEntity());
		return new EnvironmentReading(
				average.getAsDouble(),
				"on".equalsIgnoreCase(switchState),
				powerEntity != null ? powerEntity.getStateAsFloat() : null);
	}

	private void apply(EnvironmentReading reading, boolean useHomeAssistant) throws IOException {
		double averageEnvFactor = reading.averageEnvFactor();
		boolean shouldTurnOff = reading.powerOn()
				&& ((!cluster.isDehumidifier() && averageEnvFactor > cluster.getHigh())
						|| (cluster.isDehumidifier() && averageEnvFactor < cluster.getLow()));

		boolean shouldTurnOn = !reading.powerOn()
				&& ((!cluster.isDehumidifier() && averageEnvFactor < cluster.getLow())
						|| (cluster.isDehumidifier() && averageEnvFactor > cluster.getHigh()));

		try (Closeable context = LoggingContextBuilder.create()
				.addDeviceId(cluster.getIdentifier())
				.addHumidity(Double.valueOf(averageEnvFactor).intValue())
				.build()) {
			log.info(getIdentifier() + " " + cluster.getTarget() + " " + shouldTurnOff + " " + shouldTurnOn);
		}
		if (!cluster.isDehumidifier()
				&& averageEnvFactor < cluster.getLow()
				&& reading.powerOn()
				&& reading.watts() != null
				&& reading.watts() < OUT_OF_WATER_WATTAGE) {
			emailController.sendMessageThrottled(cluster.getIdentifier(), getIdentifier());
		}
		if (!shouldTurnOff && !shouldTurnOn) {
			return;
		}
		if (useHomeAssistant) {
			if (!homeAssistantController.setStateSynchronous(cluster.getSwitchEntity(), shouldTurnOn)) {
				emailController.sendMessageThrottled(cluster.getIdentifier(), getIdentifier());
			}
			return;
		}
		switchBotController.sendDeviceControlCommands(
				cluster.getSwitchId(), shouldTurnOff ? IDeviceCommands.PLUG_MINI_OFF : IDeviceCommands.PLUG_MINI_ON);
	}

	/** Human readable name for logs, resolved through switchbot only when we have a device id */
	private String getIdentifier() {
		return StringUtils.isNotBlank(cluster.getSwitchId())
				? switchBotController.getIdentifier(cluster.getSwitchId())
				: cluster.getSwitchEntity();
	}

	public void disable(boolean enabled) {
		disabled.set(enabled);
	}

	/** watts is null when we couldn't read a wattage, which suppresses the out of water check */
	private record EnvironmentReading(double averageEnvFactor, boolean powerOn, Float watts) {}
}
