package com.llmate.routing;

import com.llmate.provider.OpenAiChatSupport;
import static com.llmate.routing.RouterTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmate.dto.ChatMessageDto;
import com.llmate.exception.LlmException;
import com.llmate.model.LlmChatRequest;
import com.llmate.model.LlmMessage;
import com.llmate.provider.openaicompat.GenericOpenAiCompatibleAdapter;
import com.llmate.provider.openaiwire.OpenAiWireMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** OpenAI {@code file} content parts of chat messages: kept, sent inline by Spring AI, {@code file_id} wire-only. */
class FilePartsWireTest {

    private static final String PDF = "data:application/pdf;base64,JVBERi0xLjQK";

    private static final String ANSWER = """
        {"id":"c1","object":"chat.completion","created":1,"model":"m","choices":[
          {"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
         "usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}""";

    private static LlmMessage parse(String json) throws Exception {
        return new ObjectMapper().readValue(json, ChatMessageDto.class).toModel();
    }

    @Test
    void inlineFileIsSentAsAFilePartBySpringAi() throws Exception {
        LlmMessage m = parse("""
            {"role":"user","content":[{"type":"text","text":"summarise"},
             {"type":"file","file":{"file_data":"%s","filename":"a.pdf"}}]}""".formatted(PDF));
        assertThat(m.getContent()).isEqualTo("summarise");
        assertThat(m.getFiles()).containsExactly(Map.of("file_data", PDF, "filename", "a.pdf"));

        AtomicReference<String> body = new AtomicReference<>();
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = ANSWER.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            var adapter = new GenericOpenAiCompatibleAdapter(Deployment.builder("d1", "g", "openai-compatible", "m")
                    .apiKey("k").baseUrl("http://127.0.0.1:" + srv.getAddress().getPort()).build());
            adapter.chat(LlmChatRequest.builder().model("m").message(m).build());
            assertThat(body.get()).contains("\"type\":\"file\"").contains("\"file_data\":\"" + PDF + "\"")
                    .contains("\"filename\":\"a.pdf\"");
        } finally {
            srv.stop(0);
        }

        // mapped wire mode re-emits the part as received
        var wire = OpenAiWireMapper.chatBody(LlmChatRequest.builder().model("m").message(m).build(), false);
        assertThat(String.valueOf(wire.get("messages"))).contains("type=file").contains("filename=a.pdf");
    }

    @Test
    void fileIdPartsReachWireDeploymentsOnly() throws Exception {
        LlmMessage m = parse("""
            {"role":"user","content":[{"type":"text","text":"hi"},{"type":"file","file":{"file_id":"file-abc"}},
             {"type":"file","file":{"file_data":"%s"}}]}""".formatted(PDF));
        assertThat(m.hasFileIds()).isTrue();

        FakeAdapter openai = new FakeAdapter("openai").thenOk("never");
        Rig refused = new Rig().build(openai);
        assertThatThrownBy(() -> refused.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o")
                .message(m).build())).isInstanceOf(LlmException.class).hasMessageContaining("file_id");
        assertThat(openai.calls).isEmpty();

        FakeAdapter dropped = new FakeAdapter("openai").thenOk("ok");
        Rig drop = new Rig().configure(p -> p.getRouting().setDropParams(true)).build(dropped);
        drop.gateway.chat(LlmChatRequest.builder().provider("openai").model("gpt-4o").message(m).build());
        assertThat(dropped.calls.get(0).getMessages().get(0).getFiles()).containsExactly(Map.of("file_data", PDF));
        assertThat(m.getFiles()).hasSize(2);
    }

    @Test
    void fileWithoutDataPrefixDefaultsToPdfMedia() {
        var media = OpenAiChatSupport.fileMedia(Map.of("file_data", "JVBERi0xLjQK", "filename", "x.pdf"));
        assertThat(media.getMimeType().toString()).isEqualTo("application/pdf");
        assertThat(media.getName()).isEqualTo("x.pdf");
        assertThat(OpenAiChatSupport.fileMedia(Map.of("file_id", "file-1"))).isNull();
        assertThat(List.of(media)).hasSize(1);
    }
}
