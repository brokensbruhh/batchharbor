package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** An IDE takes its suggestions from this file. */
class SettingsHintsTests {

	@Test
	void everySettingIsExplained() throws IOException {
		List<JsonNode> settings;
		try (InputStream file = BatchHarborProperties.class
			.getResourceAsStream("/META-INF/spring-configuration-metadata.json")) {
			settings = JsonMapper.shared().readTree(file).get("properties").valueStream().toList();
		}

		assertThat(settings).extracting((it) -> it.get("name").asString())
			.contains("batchharbor.path", "batchharbor.actions.enabled", "batchharbor.heartbeat.stale-after",
					"batchharbor.masking.additional-keys");
		assertThat(settings)
			.allSatisfy((it) -> assertThat(it.has("description")).as(it.get("name").asString()).isTrue());
	}

}
