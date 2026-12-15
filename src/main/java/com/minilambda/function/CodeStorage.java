package com.minilambda.function;

import com.minilambda.MiniLambdaProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Stores uploaded code on disk as {@code <code-dir>/<random UUID>/function.py}.
 *
 * <p>Why a random directory instead of the function name:
 * <ul>
 *   <li>No user input ends up in a path, so "../../etc" style attacks are impossible.</li>
 *   <li>If a function is deleted and re-created with the same name, the new code gets a new
 *       directory. An old container can never see the new code, or the other way round.</li>
 * </ul>
 * Each function has a whole directory because a directory is what we will mount into its container.
 */
@Component
public class CodeStorage {

    static final String FILE_NAME = "function.py";

    private final Path root;

    public CodeStorage(MiniLambdaProperties properties) {
        // Docker needs absolute paths for mounts.
        this.root = properties.codeDir().toAbsolutePath().normalize();
    }

    /** Writes the code to a new directory and returns that directory's id. */
    public UUID save(InputStream code) {
        UUID codeId = UUID.randomUUID();
        try {
            Path directory = Files.createDirectories(directoryOf(codeId));
            Files.copy(code, directory.resolve(FILE_NAME));
            return codeId;
        } catch (IOException e) {
            // Do not leave a half-written directory behind, for example when the disk is full.
            delete(codeId);
            throw new UncheckedIOException("Could not store function code", e);
        }
    }

    /** Removes the code. Returns false if it could not be removed (or was already gone). */
    public boolean delete(UUID codeId) {
        return FileSystemUtils.deleteRecursively(directoryOf(codeId).toFile());
    }

    public Path directoryOf(UUID codeId) {
        return root.resolve(codeId.toString());
    }
}
