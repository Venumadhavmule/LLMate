package com.llmate.provider;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

/** HTTP client builders with a hard timeout, for the adapters whose SDK has no timeout option (Mistral, Ollama). */
public final class HttpTimeouts {

    private HttpTimeouts() {
    }

    /** Blocking client: the connect and the read both give up after {@code timeout}. */
    public static RestClient.Builder restClient(Duration timeout) {
        JdkClientHttpRequestFactory f = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeout).build());
        f.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(f);
    }

    /** Streaming client: the connection is closed after {@code timeout} without a response. */
    public static WebClient.Builder webClient(Duration timeout) {
        reactor.netty.http.client.HttpClient hc = reactor.netty.http.client.HttpClient.create()
                .responseTimeout(timeout)
                .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) Math.min(timeout.toMillis(), Integer.MAX_VALUE));
        return WebClient.builder().clientConnector(new ReactorClientHttpConnector(hc));
    }
}
