package vip.mate.llm.copilot;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "mateclaw.copilot")
public class CopilotProperties {

    private String githubToken = "";
    private Diagnostics diagnostics = new Diagnostics();

    @Getter
    @Setter
    public static class Diagnostics {

        public static final long MAX_BYTES_PER_RUN = 10_485_760L;
        public static final int MAX_RETENTION_DAYS = 7;

        private boolean enabled = false;
        private boolean rawEnabled = false;
        private boolean exchangeEnabled = false;
        private long maxBytesPerRun = MAX_BYTES_PER_RUN;
        private int retentionDays = MAX_RETENTION_DAYS;
    }
}
