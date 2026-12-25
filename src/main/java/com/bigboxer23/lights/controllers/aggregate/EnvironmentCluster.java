package com.bigboxer23.lights.controllers.aggregate;

import java.util.List;
import lombok.Data;
import org.apache.commons.lang3.StringUtils;

/** */
@Data
public class EnvironmentCluster {
	private int range = 2;

	private int target;

	private boolean isDehumidifier = false;

	/** Switchbot device id of the plug, only needed when this cluster talks to switchbot directly */
	private String switchId;

	/** Switchbot device ids of the sensors, only needed when this cluster talks to switchbot directly */
	private List<String> environmentDevices;

	/**
	 * Home assistant sensor entities to average. When these (and switchEntity) are set the cluster
	 * reads and writes through home assistant's cached state rather than the switchbot cloud api,
	 * which is aggressively rate limited.
	 */
	private List<String> environmentEntities;

	/** Home assistant switch entity for the plug (on/off state and control) */
	private String switchEntity;

	/** Home assistant sensor entity reporting wattage for the plug */
	private String switchPowerEntity;

	public double getHigh() {
		return target + range;
	}

	public double getLow() {
		return target - range;
	}

	public boolean usesHomeAssistant() {
		return environmentEntities != null && !environmentEntities.isEmpty() && StringUtils.isNotBlank(switchEntity);
	}

	/** Stable name for this cluster, used for logging and for the persisted enable/disable flag */
	public String getIdentifier() {
		return StringUtils.isNotBlank(switchId) ? switchId : switchEntity;
	}
}
