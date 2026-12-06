package devPilot.backend.services.github;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Simple delay helper to stay under GitHub API secondary rate limits during indexing.
 */
@Component
public class GitHubRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(GitHubRateLimiter.class);
    private static final long DEFAULT_DELAY_MS = 50L;

    private final long delayMs;

    /**
     * Accept the property as text so a malformed local/environment value cannot
     * prevent the Spring application context from starting.
     */
    public GitHubRateLimiter(
            @Value("${app.github.api-delay-ms:50}") String configuredDelay) {
        this.delayMs = parseDelay(configuredDelay);
    }

    private long parseDelay(String configuredDelay) {
        if (configuredDelay == null || configuredDelay.isBlank()) {
            return DEFAULT_DELAY_MS;
        }

        try {
            long parsed = Long.parseLong(configuredDelay.trim());
            if (parsed < 0) {
                log.warn("app.github.api-delay-ms must be zero or positive; using {} ms",
                        DEFAULT_DELAY_MS);
                return DEFAULT_DELAY_MS;
            }
            return parsed;
        } catch (NumberFormatException ex) {
            // Do not log the supplied value: it may accidentally contain a credential.
            log.warn("Invalid app.github.api-delay-ms value; using the default {} ms",
                    DEFAULT_DELAY_MS);
            return DEFAULT_DELAY_MS;
        }
    }

    public void pause() {
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while rate limiting", e);
        }
    }
}
