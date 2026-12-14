package it.gov.pagopa.nodetsworker.observability.apiconfig.cache;

final class ConfigCacheLogSanitizer {

  private static final int MAX_VALUE_LENGTH = 128;

  private ConfigCacheLogSanitizer() {}

  static String sanitize(String value) {
    if (value == null) {
      return null;
    }

    StringBuilder sanitized = new StringBuilder(Math.min(value.length(), MAX_VALUE_LENGTH));
    for (int offset = 0; offset < value.length();) {
      int codePoint = value.codePointAt(offset);
      int charCount = Character.charCount(codePoint);
      if (sanitized.length() + charCount > MAX_VALUE_LENGTH) {
        break;
      }
      if (Character.isISOControl(codePoint)) {
        sanitized.append(' ');
      } else {
        sanitized.appendCodePoint(codePoint);
      }
      offset += charCount;
    }
    return sanitized.toString();
  }
}
