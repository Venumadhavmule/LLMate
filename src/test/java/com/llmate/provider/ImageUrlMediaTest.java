package com.llmate.provider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.Test;
import org.springframework.ai.content.Media;

/** Anthropic's Spring AI model accepts only byte[] or String media data: an image URL must reach it as a String. */
class ImageUrlMediaTest {

    @Test
    void urlImageDataIsAString() {
        Media m = OpenAiChatSupport.media("https://x.test/a/cat.webp");
        assertInstanceOf(String.class, m.getData());
        assertEquals("https://x.test/a/cat.webp", m.getData());
        assertEquals("image/webp", m.getMimeType().toString());
    }

    @Test
    void jpegAndDataUri() {
        assertEquals("image/jpeg", OpenAiChatSupport.media("https://x.test/a.jpeg?x=1").getMimeType().toString());
        Media d = OpenAiChatSupport.media("data:image/png;base64,AAAA");
        assertInstanceOf(byte[].class, d.getData());
    }
}
