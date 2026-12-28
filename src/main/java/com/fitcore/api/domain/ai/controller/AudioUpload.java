package com.fitcore.api.domain.ai.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;

/** Identify supported recording containers without trusting a client-supplied filename. */
final class AudioUpload {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Set<String> TYPES = Set.of("audio/webm", "audio/ogg", "audio/mpeg", "audio/mp3",
        "audio/mp4", "audio/x-m4a", "audio/wav", "audio/x-wav", "audio/flac", "audio/x-flac",
        "video/webm", "video/mp4", "application/ogg", "application/octet-stream");

    private AudioUpload() {}

    static HttpEntity<ByteArrayResource> part(MultipartFile file) throws IOException {
        String contentType = file.getContentType();
        if (file.isEmpty() || contentType == null
            || !TYPES.contains(contentType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT))) {
            return null;
        }
        byte[] data = file.getBytes();
        if (data.length < 12 || data.length > MAX_BYTES) return null;
        String header = new String(data, 0, Math.min(128, data.length), StandardCharsets.ISO_8859_1);
        if (header.startsWith("\u001a\u0045\u00df\u00a3") && header.contains("webm")) {
            return audio(data, "webm", "audio/webm");
        }
        // Some mobile MediaRecorder clients label MP4 as WebM.
        if (header.startsWith("ftyp", 4)) return audio(data, "m4a", "audio/mp4");
        if (header.startsWith("OggS")) return audio(data, "ogg", "audio/ogg");
        if (header.startsWith("RIFF") && header.startsWith("WAVE", 8)) return audio(data, "wav", "audio/wav");
        if (header.startsWith("fLaC")) return audio(data, "flac", "audio/flac");
        if (header.startsWith("ID3") || ((data[0] & 0xff) == 0xff && (data[1] & 0xe0) == 0xe0)) {
            return audio(data, "mp3", "audio/mpeg");
        }
        return null;
    }

    private static HttpEntity<ByteArrayResource> audio(byte[] data, String extension, String type) {
        var resource = new ByteArrayResource(data) {
            @Override
            public String getFilename() { return "audio." + extension; }
        };
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(type));
        return new HttpEntity<>(resource, headers);
    }
}
