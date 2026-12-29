package com.bigboxer23.lights.controllers.switchbot;

import static org.junit.jupiter.api.Assertions.*;

import com.bigboxer23.lights.controllers.switchbot.SwitchBotNameSync.HaDevice;
import com.bigboxer23.lights.controllers.switchbot.SwitchBotNameSync.Rename;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SwitchBotNameSyncTest {

	@Test
	void renamesWhenCloudNameDiffers() {
		List<Rename> renames = SwitchBotNameSync.planRenames(
				Map.of("DCDA0CAB2B86", "Boom room light"),
				List.of(new HaDevice("dev1", "BM Light", Set.of("DCDA0CAB2B86"))));
		assertEquals(List.of(new Rename("dev1", "BM Light", "Boom room light")), renames);
	}

	@Test
	void skipsMatchingAndUnmatchedDevices() {
		List<Rename> renames = SwitchBotNameSync.planRenames(
				Map.of("DCDA0CAB2B86", "Boom room light"),
				List.of(
						new HaDevice("dev1", "Boom room light", Set.of("DCDA0CAB2B86")),
						new HaDevice("dev2", "Curtain 131E", Set.of("E56C5DB2131E"))));
		assertTrue(renames.isEmpty());
	}

	@Test
	void trimsCloudNames() {
		List<Rename> renames = SwitchBotNameSync.planRenames(
				Map.of("AABBCCDDEEFF", "S3 chlorinator "),
				List.of(
						new HaDevice("dev1", "S3 chlorinator", Set.of("AABBCCDDEEFF")),
						new HaDevice("dev2", "Old", Set.of("112233445566"))));
		assertTrue(renames.isEmpty());
	}

	@Test
	void normalizesMacs() {
		assertEquals("E56C5DB2131E", SwitchBotNameSync.normalizeMac("e5:6c:5d:b2:13:1e"));
		assertEquals("DCDA0CAB2B86", SwitchBotNameSync.normalizeMac("DCDA0CAB2B86"));
	}
}
