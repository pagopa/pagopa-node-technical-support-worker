package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class CacheUpdateEvent {

  private String cacheVersion;
  private String version;
  private String timestamp;
}
