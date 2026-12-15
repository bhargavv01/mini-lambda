package com.minilambda.function;

import com.minilambda.MiniLambdaProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Plain unit test: no Spring and no database, just the class and a temporary directory. */
class CodeStorageTest {

    @TempDir
    Path tempDir;

    private CodeStorage storage;

    @BeforeEach
    void setUp() {
        storage = new CodeStorage(new MiniLambdaProperties(tempDir, null));
    }

    @Test
    void savesAndDeletesCode() {
        UUID codeId = storage.save(new ByteArrayInputStream("x = 1".getBytes()));

        assertThat(storage.directoryOf(codeId).resolve("function.py")).hasContent("x = 1");

        assertThat(storage.delete(codeId)).isTrue();
        assertThat(storage.directoryOf(codeId)).doesNotExist();
    }

    @Test
    void leavesNothingBehindWhenWritingFails() throws IOException {
        InputStream broken = new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("connection lost");
            }
        };

        assertThatThrownBy(() -> storage.save(broken)).isInstanceOf(UncheckedIOException.class);

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
    }
}
