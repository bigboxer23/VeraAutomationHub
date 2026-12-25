package com.bigboxer23.lights.controllers.switchbot;

import com.bigboxer23.lights.controllers.EmailController;
import com.bigboxer23.lights.controllers.homeassistant.HomeAssistantController;
import com.bigboxer23.lights.util.IErrorConstants;
import com.bigboxer23.switch_bot.IDeviceCommands;
import com.bigboxer23.switch_bot.IDeviceTypes;
import com.bigboxer23.switch_bot.SwitchBotApi;
import com.bigboxer23.switch_bot.data.Device;
import com.bigboxer23.switch_bot.data.DeviceCommand;
import com.bigboxer23.switch_bot.data.IApiResponse;
import com.bigboxer23.utils.command.RetryingCommand;
import com.bigboxer23.utils.command.VoidCommand;
import com.bigboxer23.utils.environment.EnvironmentUtils;
import com.bigboxer23.utils.logging.LoggingContextBuilder;
import com.bigboxer23.utils.logging.WrappingCloseable;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** */
@Slf4j
@Tag(name = "Switchbot Service", description = "Expose APIs needed to interface w/switchbot devices")
@RestController
public class SwitchBotController {
	@Value("${switchbot_token}")
	private String token;

	@Value("${switchbot_secret}")
	private String secret;

	/**
	 * Home assistant cover entities for the curtains. These are served by the local bluetooth
	 * integration, so opening and closing through them never touches the rate limited cloud api.
	 */
	@Value("${curtainEntities:}")
	private List<String> curtainEntities;

	private List<String> curtains;

	private SwitchBotApi api;

	private EmailController emailController;

	private final HomeAssistantController homeAssistantController;

	public SwitchBotController(EmailController emailController, HomeAssistantController homeAssistantController) {
		this.emailController = emailController;
		this.homeAssistantController = homeAssistantController;
	}

	public synchronized SwitchBotApi getSwitchbotAPI() throws IOException {
		if (api == null) {
			log.info("initializing switchbot API");
			api = SwitchBotApi.getInstance(token, secret);
		}
		return api;
	}

	public String getIdentifier(String deviceId) {
		try {
			deviceId = deviceId + ":" + getSwitchbotAPI().getDeviceApi().getDeviceNameFromId(deviceId);
		} catch (IOException e) {
			log.error("getIdentifier", e);
		}
		return deviceId;
	}

	private List<String> getCurtains() throws IOException {
		if (curtains == null) {
			curtains = RetryingCommand.builder()
					.identifier("Fetching CurtainIdFetch")
					.buildAndExecute(() -> getSwitchbotAPI().getDeviceApi().getDevices().stream()
							.filter(device -> IDeviceTypes.CURTAIN.equals(device.getDeviceType()))
							/*.filter(Device::isMaster)
							.findAny()*/
							.map(Device::getDeviceId)
							.toList());
		}
		return curtains;
	}

	@GetMapping(value = "/S/switchbot/openCurtain", produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(summary = "Open curtains", description = "call home assistant to open curtains")
	@ApiResponses({
		@ApiResponse(responseCode = HttpURLConnection.HTTP_BAD_REQUEST + "", description = "Bad request"),
		@ApiResponse(responseCode = HttpURLConnection.HTTP_OK + "", description = "success")
	})
	public void openCurtains() throws IOException {
		moveCurtains(true);
	}

	@GetMapping(value = "/S/switchbot/closeCurtain", produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(summary = "Close curtains", description = "call home assistant to close curtains")
	@ApiResponses({
		@ApiResponse(responseCode = HttpURLConnection.HTTP_BAD_REQUEST + "", description = "Bad request"),
		@ApiResponse(responseCode = HttpURLConnection.HTTP_OK + "", description = "success")
	})
	public void closeCurtains() throws IOException {
		moveCurtains(false);
	}

	private void moveCurtains(boolean open) throws IOException {
		try (WrappingCloseable c = LoggingContextBuilder.create().addTraceId().build()) {
			if (curtainEntities == null || curtainEntities.isEmpty()) {
				moveCurtainsViaSwitchBot(open);
				return;
			}
			for (String entityId : curtainEntities) {
				if (!homeAssistantController.setCoverSynchronous(entityId, open)) {
					log.warn("failed to {} {}", open ? "open" : "close", entityId);
					emailController.sendMessageThrottled(
							entityId, entityId, IErrorConstants.emailSubject, IErrorConstants.emailBody);
				}
			}
		}
	}

	private void moveCurtainsViaSwitchBot(boolean open) throws IOException {
		for (String curtainId : getCurtains()) {
			RetryingCommand.builder()
					.identifier((open ? "Open " : "Close ") + getIdentifier(curtainId))
					.failureCommand(failureCommand(curtainId))
					.buildAndExecute(() -> {
						getSwitchbotAPI()
								.getDeviceApi()
								.sendDeviceControlCommands(
										curtainId, open ? IDeviceCommands.CURTAIN_OPEN : IDeviceCommands.CURTAIN_CLOSE);
						return null;
					});
		}
	}

	@GetMapping(value = "/S/switchbot/setPosition/{deviceId}/{command}", produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(summary = "control plug mini", description = "call switchbot api to set device position")
	@ApiResponses({
		@ApiResponse(responseCode = HttpURLConnection.HTTP_BAD_REQUEST + "", description = "Bad request"),
		@ApiResponse(responseCode = HttpURLConnection.HTTP_OK + "", description = "success")
	})
	public void setPosition(
			@Parameter(description = "deviceId to run command on") @PathVariable(value = "deviceId") String deviceId,
			@Parameter(description = "Possible values [0-100]") @PathVariable(value = "command") int command)
			throws IOException {
		sendDeviceControlCommands(deviceId, IDeviceCommands.rollerShadePosition(command));
	}

	@GetMapping(value = "/S/switchbot/plugmini/{deviceId}/{command}", produces = MediaType.APPLICATION_JSON_VALUE)
	@Operation(summary = "control plug mini", description = "call switchbot api to control plug mini")
	@ApiResponses({
		@ApiResponse(responseCode = HttpURLConnection.HTTP_BAD_REQUEST + "", description = "Bad request"),
		@ApiResponse(responseCode = HttpURLConnection.HTTP_OK + "", description = "success")
	})
	public void plugMini(
			@Parameter(description = "deviceId to run command on") @PathVariable(value = "deviceId") String deviceId,
			@Parameter(description = "command to run.  Possible values [0-100, ON, OFF]")
					@PathVariable(value = "command")
					String command)
			throws IOException {
		sendDeviceControlCommands(
				deviceId,
				"on".equalsIgnoreCase(command) ? IDeviceCommands.PLUG_MINI_ON : IDeviceCommands.PLUG_MINI_OFF);
	}

	public VoidCommand failureCommand(String deviceId) {
		return () -> emailController.sendMessageThrottled(
				deviceId, getIdentifier(deviceId), IErrorConstants.emailSubject, IErrorConstants.emailBody);
	}

	public Device getDeviceStatus(String deviceId) throws IOException {
		Device device = RetryingCommand.builder()
				.identifier("Device Status " + getIdentifier(deviceId))
				.failureCommand(failureCommand(deviceId))
				.buildAndExecute(() -> getSwitchbotAPI().getDeviceApi().getDeviceStatus(deviceId));
		try (WrappingCloseable i = LoggingContextBuilder.create()
				.addDeviceId(device.getDeviceId())
				.addTemperature(
						device.getTemperature() != 0
								? EnvironmentUtils.celciusToFahrenheit(device.getTemperature())
								: device.getTemperature())
				.addWatts(device.getWatts())
				.addHumidity(device.getHumidity())
				.addCO2(device.getCo2())
				.addCommand("status")
				.build()) {
			log.info("Device Status: {}", getSwitchbotAPI().getDeviceApi().getDeviceNameFromId(deviceId));
			return device;
		}
	}

	/**
	 * Turn a plug on or off. An id containing a "." is a home assistant entity (e.g.
	 * switch.plug_mini_c196), served by the local bluetooth integration so it never touches the rate
	 * limited cloud api. Anything else is treated as a switchbot cloud device id.
	 */
	public void setPlugPower(String deviceOrEntityId, boolean on) throws IOException {
		if (!isHomeAssistantEntity(deviceOrEntityId)) {
			sendDeviceControlCommands(
					deviceOrEntityId, on ? IDeviceCommands.PLUG_MINI_ON : IDeviceCommands.PLUG_MINI_OFF);
			return;
		}
		if (!homeAssistantController.setStateSynchronous(deviceOrEntityId, on)) {
			log.warn("failed to turn {} {}", deviceOrEntityId, on ? "on" : "off");
			emailController.sendMessageThrottled(
					deviceOrEntityId, deviceOrEntityId, IErrorConstants.emailSubject, IErrorConstants.emailBody);
		}
	}

	public static boolean isHomeAssistantEntity(String id) {
		return id != null && id.contains(".");
	}

	public IApiResponse sendDeviceControlCommands(String deviceId, DeviceCommand command) throws IOException {
		try (WrappingCloseable i = LoggingContextBuilder.create()
				.addDeviceId(deviceId)
				.addCommand(command.getCommand())
				.addTraceId()
				.build()) {
			log.info(
					"sendDeviceControlCommands: {}",
					getSwitchbotAPI().getDeviceApi().getDeviceNameFromId(deviceId));
			return RetryingCommand.builder()
					.identifier(command.getCommand() + getIdentifier(deviceId))
					.failureCommand(failureCommand(deviceId))
					.buildAndExecute(
							() -> getSwitchbotAPI().getDeviceApi().sendDeviceControlCommands(deviceId, command));
		}
	}
}
