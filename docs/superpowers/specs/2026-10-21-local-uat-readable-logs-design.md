# Local UAT readable logs

## Goal

Show human-readable console logs when the application is launched locally from
the IntelliJ `uat` run configuration, without changing the deployed UAT logging
format or Helm configuration.

## Design

Set `QUARKUS_LOG_CONSOLE_JSON=false` in the local `.run/uat.run.xml`
configuration. Quarkus reads this environment variable as a configuration
override, so the setting is limited to that local launch. Do not change
`application.properties`, Helm values, or deployment configuration.

## Validation

Verify the run configuration contains the environment override and that the
existing application and Helm files remain unchanged. A full application
startup is not part of this change.
