package com.llmate.mcp;

import com.llmate.config.LlmateProperties;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The MCP servers declared in {@code llmate.mcp.servers[n]}, by name (LiteLLM: the proxy's MCP server manager). */
@Component
public class McpRegistry {

    private final Map<String, McpClient> clients = new LinkedHashMap<>();
    private final int maxRounds;

    public McpRegistry(LlmateProperties props) {
        var cfg = props.getMcp();
        this.maxRounds = cfg.getMaxRounds();
        for (var s : cfg.getServers()) {
            clients.put(s.getName(), new McpClient(s.getName(), s.getUrl(), s.getHeaders(), Duration.ofSeconds(cfg.getTimeoutSeconds())));
        }
    }

    public Map<String, McpClient> servers() {
        return clients;
    }

    public int maxRounds() {
        return maxRounds;
    }
}
