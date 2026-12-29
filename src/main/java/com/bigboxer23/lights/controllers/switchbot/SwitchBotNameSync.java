package com.bigboxer23.lights.controllers.switchbot;

import com.bigboxer23.lights.controllers.homeassistant.HomeAssistantWebSocket;
import com.bigboxer23.switch_bot.data.Device;
import com.bigboxer23.utils.command.RetryingCommand;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Keeps the names of SwitchBot devices in Home Assistant's local bluetooth integration in step with
 * the names set in the SwitchBot app. The SwitchBot cloud device list is the source of truth; its
 * deviceId is the device's bluetooth MAC without colons, which is how devices are matched. Only
 * device names are changed, never entity IDs.
 *
 * <p>Each run compares against what Home Assistant currently has rather than a cached copy, so the
 * first run (or the first after downtime) catches up on anything that changed in the meantime.
 */
@Slf4j
@Component
public class SwitchBotNameSync {
	private static final String BLUETOOTH_DOMAIN = "switchbot";

	private final SwitchBotController switchBotController;

	@Value("${homeAssistantUrl}")
	private String homeAssistantUrl;

	@Value("${homeAssistantToken}")
	private String homeAssistantToken;

	/** When true, only log the renames that would happen. */
	@Value("${switchbotNameSync.dryRun:true}")
	private boolean dryRun;

	public SwitchBotNameSync(SwitchBotController switchBotController) {
		this.switchBotController = switchBotController;
	}

	record HaDevice(String id, String currentName, Set<String> macs) {}

	record Rename(String deviceId, String from, String to) {}

	@Scheduled(initialDelay = 60000, fixedDelay = 3600000) // 1 min after start, then hourly
	public void sync() {
		try {
			Map<String, String> cloudNames = cloudNamesByMac();
			try (HomeAssistantWebSocket ws = HomeAssistantWebSocket.connect(homeAssistantUrl, homeAssistantToken)) {
				List<Rename> renames = planRenames(cloudNames, bluetoothDevices(ws));
				if (renames.isEmpty()) {
					log.info("switchbot name sync: all bluetooth device names match the switchbot app");
					return;
				}
				for (Rename rename : renames) {
					if (dryRun) {
						log.info(
								"switchbot name sync (dry run): would rename \"{}\" to \"{}\"",
								rename.from(),
								rename.to());
						continue;
					}
					ws.call(
							"config/device_registry/update",
							Map.of("device_id", rename.deviceId(), "name_by_user", rename.to()));
					log.info("switchbot name sync: renamed \"{}\" to \"{}\"", rename.from(), rename.to());
				}
			}
		} catch (IOException e) {
			log.warn("switchbot name sync failed", e);
		}
	}

	private Map<String, String> cloudNamesByMac() throws IOException {
		List<Device> devices = RetryingCommand.builder()
				.identifier("SwitchBot name sync device list")
				.buildAndExecute(() ->
						switchBotController.getSwitchbotAPI().getDeviceApi().getDevices());
		Map<String, String> names = new HashMap<>();
		for (Device device : devices) {
			if (device.getDeviceId() != null && device.getDeviceName() != null) {
				names.put(normalizeMac(device.getDeviceId()), device.getDeviceName());
			}
		}
		return names;
	}

	private List<HaDevice> bluetoothDevices(HomeAssistantWebSocket ws) throws IOException {
		Set<String> entryIds = new HashSet<>();
		for (JsonNode entry : ws.call("config_entries/get", Map.of("domain", BLUETOOTH_DOMAIN))) {
			entryIds.add(entry.path("entry_id").asText());
		}
		List<HaDevice> devices = new ArrayList<>();
		for (JsonNode device : ws.call("config/device_registry/list", Map.of())) {
			boolean fromBluetooth = false;
			for (JsonNode entryId : device.path("config_entries")) {
				fromBluetooth |= entryIds.contains(entryId.asText());
			}
			if (!fromBluetooth) {
				continue;
			}
			Set<String> macs = new HashSet<>();
			for (JsonNode connection : device.path("connections")) {
				macs.add(normalizeMac(connection.path(1).asText()));
			}
			String name = device.path("name_by_user").isTextual()
					? device.path("name_by_user").asText()
					: device.path("name").asText();
			devices.add(new HaDevice(device.path("id").asText(), name, macs));
		}
		return devices;
	}

	/** Pair each bluetooth device with its cloud name by MAC and keep the ones whose name differs. */
	static List<Rename> planRenames(Map<String, String> cloudNamesByMac, List<HaDevice> devices) {
		List<Rename> renames = new ArrayList<>();
		for (HaDevice device : devices) {
			device.macs().stream()
					.map(cloudNamesByMac::get)
					.filter(name -> name != null && !name.isBlank())
					.map(String::trim)
					.findFirst()
					.filter(name -> !name.equals(device.currentName()))
					.ifPresent(name -> renames.add(new Rename(device.id(), device.currentName(), name)));
		}
		return renames;
	}

	static String normalizeMac(String mac) {
		return mac.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.ROOT);
	}
}
