package com.llmate.openai;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** A multipart request re-encoded as is, with the {@code model} part replaceable (the deployment's model name). */
record MultipartBody(String contentType, Function<String, byte[]> build) {

    static MultipartBody of(HttpServletRequest req) throws IOException {
        String boundary = "llmate" + UUID.randomUUID().toString().replace("-", "");
        List<Object[]> parts = new ArrayList<>();
        try {
            for (Part part : req.getParts()) {
                byte[] bytes;
                try (var in = part.getInputStream()) {
                    bytes = in.readAllBytes();
                }
                boolean isModel = "model".equals(part.getName()) && part.getSubmittedFileName() == null;
                parts.add(new Object[] {part.getHeader("Content-Disposition"), part.getContentType(), bytes, isModel});
            }
        } catch (jakarta.servlet.ServletException e) {
            throw new OpenAiController.OpenAiBadRequest("invalid multipart body: " + e.getMessage(), null, "invalid_request");
        }
        Function<String, byte[]> build = m -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (Object[] p : parts) {
                out.writeBytes(("--" + boundary + "\r\nContent-Disposition: " + p[0] + "\r\n").getBytes(StandardCharsets.UTF_8));
                if (p[1] != null) {
                    out.writeBytes(("Content-Type: " + p[1] + "\r\n").getBytes(StandardCharsets.UTF_8));
                }
                out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
                out.writeBytes(m != null && (boolean) p[3] ? m.getBytes(StandardCharsets.UTF_8) : (byte[]) p[2]);
                out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
            }
            out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return out.toByteArray();
        };
        return new MultipartBody("multipart/form-data; boundary=" + boundary, build);
    }
}
