package by.marketplace.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class StartupLogger {

    private final Environment env;
    private final AppProperties properties;

    public StartupLogger(Environment env, AppProperties properties) {
        this.env = env;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logStartupConfig() {
        log.info("Application started: profiles={}, bepaid.testMode={}, s3.endpoint={}, app.apiPublicUrl={}, app.frontendUrl={}",
                String.join(",", env.getActiveProfiles()),
                env.getProperty("bepaid.test-mode"),
                env.getProperty("s3.endpoint"),
                properties.apiPublicUrl(),
                properties.frontendUrl());
    }
}