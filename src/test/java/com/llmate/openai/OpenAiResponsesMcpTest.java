package com.llmate.openai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.llmate.mcp.McpRegistry;
import com.llmate.routing.RouterTestSupportAccess;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** {@code mcp} tools of {@code /v1/responses} executed by the gateway against a fake streamable-HTTP MCP server. */
class OpenAiResponsesMcpTest {

    @Test
    void mcpToolsAreListedCalledAndTheAnswerFollows() throws Exception {
        List<String> methods = new ArrayList<>();
        ObjectMapper om = new ObjectMapper();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/mcp", ex -> {
            Map<?, ?> req = om.readValue(ex.getRequestBody(), Map.class);
            String method = (String) req.get("method");
            methods.add(method);
            String result = switch (method) {
                case "initialize" -> "{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{}}";
                case "tools/list" -> "{\"tools\":[{\"name\":\"add\",\"description\":\"adds\",\"inputSchema\":{\"type\":\"object\"}},"
                        + "{\"name\":\"hidden\",\"inputSchema\":{\"type\":\"object\"}}]}";
                case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":\"42\"}]}";
                default -> null;
            };
            if (result == null) {
                ex.sendResponseHeaders(202, -1);
            } else {
                byte[] b = ("{\"jsonrpc\":\"2.0\",\"id\":" + req.get("id") + ",\"result\":" + result + "}").getBytes();
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            }
            ex.close();
        });
        srv.start();
        try {
            var f = RouterTestSupportAccess.scriptedToolThenText("a", "calc__add", "{\"a\":1}", "The sum is 42");
            var props = new com.llmate.config.LlmateProperties();
            var s = new com.llmate.config.LlmateProperties.McpServer();
            s.setName("calc");
            s.setUrl("http://127.0.0.1:" + srv.getAddress().getPort() + "/mcp");
            props.getMcp().getServers().add(s);
            var c = new OpenAiResponsesController(f.gateway());
            c.setMcp(new McpRegistry(props));
            MockMvc m = MockMvcBuilders.standaloneSetup(c).setControllerAdvice(new OpenAiExceptionHandler()).build();
            String tool = "{\"type\":\"mcp\",\"server_label\":\"calc\",\"server_url\":\"llmate_mcp/calc\",\"require_approval\":\"never\","
                    + "\"allowed_tools\":[\"add\"]}";
            var started = m.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"model\":\"a/m\",\"input\":\"1+1?\",\"tools\":[" + tool + "]}"))
                    .andExpect(request().asyncStarted()).andReturn();
            String out = m.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat((String) JsonPath.read(out, "$.output[0].type")).isEqualTo("mcp_list_tools");
            assertThat((List<?>) JsonPath.read(out, "$.output[0].tools")).hasSize(1);
            assertThat((String) JsonPath.read(out, "$.output[1].type")).isEqualTo("mcp_call");
            assertThat((String) JsonPath.read(out, "$.output[1].output")).isEqualTo("42");
            assertThat((String) JsonPath.read(out, "$.output[1].name")).isEqualTo("add");
            assertThat((String) JsonPath.read(out, "$.output[2].content[0].text")).isEqualTo("The sum is 42");
            assertThat(methods).containsExactly("initialize", "notifications/initialized", "tools/list", "tools/call");

            var streamed = m.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"model\":\"a/m\",\"input\":\"1+1?\",\"stream\":true,\"tools\":[" + tool + "]}"))
                    .andExpect(request().asyncStarted()).andReturn();
            m.perform(asyncDispatch(streamed)).andExpect(status().isOk());
            // MockMvc captures only the first SSE frames: check the replayed event order on the plain response
            @SuppressWarnings("unchecked")
            Map<String, Object> resp = om.readValue(out, Map.class);
            List<String> types = OpenAiResponsesController.replay(resp).map(e -> e.event()).collectList().block();
            assertThat(types).containsSubsequence("response.created", "response.mcp_list_tools.completed", "response.mcp_call_arguments.done",
                    "response.mcp_call.completed", "response.output_text.delta", "response.completed");

            var refused = m.perform(post("/v1/responses").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"model\":\"a/m\",\"input\":\"x\",\"tools\":[{\"type\":\"mcp\",\"server_url\":\"llmate_mcp\"}]}"))
                    .andExpect(request().asyncStarted()).andReturn();
            m.perform(asyncDispatch(refused)).andExpect(status().isBadRequest());
        } finally {
            srv.stop(0);
        }
    }
}
