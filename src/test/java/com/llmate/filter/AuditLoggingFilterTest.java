package com.llmate.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.llmate.routing.RoutingDecision;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AuditLoggingFilterTest {

    @Test
    void routeDecisionIsLoggedOncePerCallWithTheServedTarget() {
        Logger logger = (Logger) LoggerFactory.getLogger(AuditLoggingFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Level before = logger.getLevel();
        logger.setLevel(Level.INFO); // other tests may have raised the level: the audit line is INFO
        logger.addAppender(appender);
        try {
            new AuditLoggingFilter().onDecision(new RoutingDecision("chat", "fast", List.of("fast"), "openai/gpt-4o",
                    List.of("openai/gpt-4o", "ollama/llama3"), "ollama/llama3", 1, 2, null, null, null, "simple"));
            List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(lines).hasSize(1);
            assertThat(lines.get(0)).contains("requested=fast").contains("served=ollama/llama3")
                    .contains("fallbackDepth=1").contains("retries=2").contains("error=none").contains("tier=simple");
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(before);
        }
    }
}
