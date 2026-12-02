package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest
class ConfigDataV1Test {

  @Inject
  ObjectMapper objectMapper;

  @Test
  void deserializesVersionAndAllConfigurationMaps() throws Exception {
    String json = """
                {
                  "version": "v1",
                  "stations": {"station-1": {"name": "station"}},
                  "creditorInstitutions": {"ci-1": {"name": "institution"}},
                  "psps": {"psp-1": {"name": "psp"}},
                  "creditorInstitutionStations": {"ci-station-1": {"name": "link"}},
                  "pspBrokers": {"broker-1": {"name": "broker"}}
                }
                """;

    ConfigDataV1 config = objectMapper.readValue(json, ConfigDataV1.class);

    assertEquals("v1", config.getVersion());
    assertEquals("station", config.getStations().get("station-1").get("name").asText());
    assertEquals("institution", config.getCreditorInstitutions().get("ci-1").get("name").asText());
    assertEquals("psp", config.getPsps().get("psp-1").get("name").asText());
    assertEquals("link", config.getCreditorInstitutionStations().get("ci-station-1").get("name").asText());
    assertEquals("broker", config.getPspBrokers().get("broker-1").get("name").asText());
  }

  @Test
  void defaultsAbsentMapsToEmpty() throws Exception {
    ConfigDataV1 config = objectMapper.readValue("{\"version\":\"v1\"}", ConfigDataV1.class);

    assertEquals("v1", config.getVersion());
    assertEquals(0, config.getStations().size());
    assertEquals(0, config.getCreditorInstitutions().size());
    assertEquals(0, config.getPsps().size());
    assertEquals(0, config.getCreditorInstitutionStations().size());
    assertEquals(0, config.getPspBrokers().size());
  }

  @Test
  void ignoresUnknownProperties() throws Exception {
    ConfigDataV1 config = objectMapper.readValue(
        "{\"version\":\"v1\",\"futureField\":{\"value\":true}}", ConfigDataV1.class);

    assertEquals("v1", config.getVersion());
  }
}
