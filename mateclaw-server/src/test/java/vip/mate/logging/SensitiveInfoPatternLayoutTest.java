package vip.mate.logging;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class SensitiveInfoPatternLayoutTest {

    @Test
    void redactsCredentialValuesWhenSensitiveLoggingIsDisabled() {
        String secret = "ghp_PLACEHOLDEREXAMPLEVALUENOTAREALKEY";
        SensitiveInfoPatternLayout layout = layout(false);

        String output = layout.doLayout(event("GitHub token=" + secret));

        assertFalse(output.contains(secret), output);
        assertEquals("GitHub token=[redacted]" + System.lineSeparator(), output);
    }

    @Test
    void preservesCredentialValuesWhenSensitiveLoggingIsEnabled() {
        String message = "GitHub token=ghp_PLACEHOLDEREXAMPLEVALUENOTAREALKEY";
        SensitiveInfoPatternLayout layout = layout(true);

        assertEquals(message + System.lineSeparator(), layout.doLayout(event(message)));
    }

    private static SensitiveInfoPatternLayout layout(boolean sensitiveInfoEnabled) {
        LoggerContext context = new LoggerContext();
        SensitiveInfoPatternLayout layout = new SensitiveInfoPatternLayout();
        layout.setContext(context);
        layout.setPattern("%msg%n");
        layout.setSensitiveInfoEnabled(sensitiveInfoEnabled);
        layout.start();
        return layout;
    }

    private static LoggingEvent event(String message) {
        LoggingEvent event = new LoggingEvent();
        event.setMessage(message);
        return event;
    }
}
