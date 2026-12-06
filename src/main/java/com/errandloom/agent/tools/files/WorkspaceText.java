package com.errandloom.agent.tools.files;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

final class WorkspaceText {
    static final int MAX_FILE_BYTES = 8 * 1024;

    private WorkspaceText() {}

    static String read(Path file) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("Размер файла превышает 8 КиБ.");
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    static byte[] encodeEdit(String text) throws IOException {
        if (text.length() > MAX_FILE_BYTES) {
            throw new IOException("Размер правки превышает 8 КиБ.");
        }
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        if (encoded.remaining() > MAX_FILE_BYTES) {
            throw new IOException("Размер правки превышает 8 КиБ.");
        }
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
    }
}
