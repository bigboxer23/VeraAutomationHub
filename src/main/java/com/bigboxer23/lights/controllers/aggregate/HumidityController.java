package com.bigboxer23.lights.controllers.aggregate;

import com.bigboxer23.lights.controllers.EmailController;
import com.bigboxer23.lights.controllers.homeassistant.HomeAssistantController;
import com.bigboxer23.lights.controllers.switchbot.SwitchBotController;
import java.io.IOException;

/** */
public class HumidityController extends AbstractEnvironmentController {
	public HumidityController(SwitchBotController controller, EmailController emailController, String heaterMap) {
		super(controller, emailController, heaterMap);
	}

	public HumidityController(
			SwitchBotController controller,
			HomeAssistantController homeAssistantController,
			EmailController emailController,
			String heaterMap) {
		super(controller, homeAssistantController, emailController, heaterMap);
	}

	@Override
	public float getEnvironmentValue(String identifier, String deviceId, SwitchBotController controller)
			throws IOException {
		return controller.getDeviceStatus(deviceId).getHumidity();
	}
}
