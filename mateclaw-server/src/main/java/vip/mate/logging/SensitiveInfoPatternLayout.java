package vip.mate.logging;

import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.ILoggingEvent;
import vip.mate.common.text.SecretRedactor;

public class SensitiveInfoPatternLayout extends PatternLayout {

    private boolean sensitiveInfoEnabled;

    public void setSensitiveInfoEnabled(boolean sensitiveInfoEnabled) {
        this.sensitiveInfoEnabled = sensitiveInfoEnabled;
    }

    @Override
    public String doLayout(ILoggingEvent event) {
        String output = super.doLayout(event);
        return sensitiveInfoEnabled ? output : SecretRedactor.redact(output);
    }
}
