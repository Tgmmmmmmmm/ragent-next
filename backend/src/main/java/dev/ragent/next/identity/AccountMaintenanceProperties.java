package dev.ragent.next.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.maintenance")
public record AccountMaintenanceProperties(String command, String username, String instanceId) {
}
