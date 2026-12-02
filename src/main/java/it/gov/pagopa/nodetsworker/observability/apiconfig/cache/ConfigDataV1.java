package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class ConfigDataV1 {

  private String version;
  private Map<String, JsonNode> stations = new LinkedHashMap<>();
  private Map<String, JsonNode> creditorInstitutions = new LinkedHashMap<>();
  private Map<String, JsonNode> psps = new LinkedHashMap<>();
  private Map<String, JsonNode> creditorInstitutionStations = new LinkedHashMap<>();
  private Map<String, JsonNode> pspBrokers = new LinkedHashMap<>();
}
