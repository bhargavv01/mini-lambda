package com.minilambda.function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests the whole application, from HTTP request to a real PostgreSQL. We use PostgreSQL rather
 * than an in-memory database so that the migrations and the UNIQUE constraint are tested too.
 */
@SpringBootTest
@AutoConfigureMockMvc // MockMvc sends requests to the controllers without opening a network port
@Testcontainers
class FunctionApiTest {

    // static = one container for all tests in this class.
    // @ServiceConnection points spring.datasource.* at this container.
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @TempDir
    static Path codeDir;

    @DynamicPropertySource
    static void useTemporaryCodeDirectory(DynamicPropertyRegistry registry) {
        registry.add("mini-lambda.code-dir", () -> codeDir);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    FunctionService functionService;

    @BeforeEach
    void deleteAllFunctions() {
        functionService.findAll().forEach(function -> functionService.delete(function.getName()));
    }

    @Test
    void createsFunctionAndStoresItsCode() throws Exception {
        mockMvc.perform(upload("hello").param("handler", "main").param("memoryMb", "256").param("timeoutMs", "5000"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/functions/hello"))
                .andExpect(jsonPath("$.name").value("hello"))
                .andExpect(jsonPath("$.handler").value("main"))
                .andExpect(jsonPath("$.memoryMb").value(256))
                .andExpect(jsonPath("$.timeoutMs").value(5000));

        mockMvc.perform(get("/functions/hello"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("hello"));
        assertThat(codeDirectories()).hasSize(1);
        assertThat(codeDirectories().getFirst().resolve("function.py")).hasContent("def handler(event): return event");
    }

    @Test
    void usesDefaultsForOmittedFields() throws Exception {
        mockMvc.perform(upload("hello"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.handler").value("handler"))
                .andExpect(jsonPath("$.memoryMb").value(128))
                .andExpect(jsonPath("$.timeoutMs").value(3000));
    }

    @Test
    void listsFunctionsSortedByName() throws Exception {
        mockMvc.perform(upload("zebra")).andExpect(status().isCreated());
        mockMvc.perform(upload("apple")).andExpect(status().isCreated());

        mockMvc.perform(get("/functions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].name", contains("apple", "zebra")));
    }

    @Test
    void deleteRemovesRowAndCode() throws Exception {
        mockMvc.perform(upload("hello")).andExpect(status().isCreated());

        mockMvc.perform(delete("/functions/hello")).andExpect(status().isNoContent());

        mockMvc.perform(get("/functions/hello")).andExpect(status().isNotFound());
        mockMvc.perform(delete("/functions/hello")).andExpect(status().isNotFound());
        assertThat(codeDirectories()).isEmpty();
    }

    @Test
    void reportsEveryInvalidField() throws Exception {
        mockMvc.perform(multipart("/functions")
                        .param("name", "../evil")
                        .param("handler", "os.system")
                        .param("memoryMb", "1")
                        .param("timeoutMs", "999999"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.code").exists())
                .andExpect(jsonPath("$.errors.name").exists())
                .andExpect(jsonPath("$.errors.handler").exists())
                .andExpect(jsonPath("$.errors.memoryMb").exists())
                .andExpect(jsonPath("$.errors.timeoutMs").exists());
    }

    @Test
    void rejectsNonNumericMemory() throws Exception {
        mockMvc.perform(upload("hello").param("memoryMb", "lots"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.memoryMb").value("has the wrong type"));
    }

    @Test
    void rejectsFilesThatAreNotPythonOrAreEmpty() throws Exception {
        mockMvc.perform(multipart("/functions").file(file("code.txt", "hi")).param("name", "hello"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(multipart("/functions").file(file("code.py", "")).param("name", "hello"))
                .andExpect(status().isBadRequest());
        assertThat(codeDirectories()).isEmpty();
    }

    /** The race that a "check, then insert" in Java would lose. */
    @Test
    void onlyOneOfManySimultaneousUploadsWithTheSameNameWins() throws Exception {
        int requests = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests; i++) {
                results.add(executor.submit(() -> {
                    start.await(); // hold every thread here so they all start together
                    return mockMvc.perform(upload("same")).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
        } // close() waits for all tasks to finish

        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> result : results) {
            statuses.add(result.get());
        }
        assertThat(statuses).filteredOn(status -> status == 201).hasSize(1);
        assertThat(statuses).filteredOn(status -> status == 409).hasSize(requests - 1);
        // The losers must also have cleaned up the code they wrote.
        assertThat(codeDirectories()).hasSize(1);
    }

    private static MockMultipartHttpServletRequestBuilder upload(String name) {
        MockMultipartHttpServletRequestBuilder request =
                multipart("/functions").file(file("code.py", "def handler(event): return event"));
        request.param("name", name);
        return request;
    }

    private static MockMultipartFile file(String fileName, String content) {
        return new MockMultipartFile("code", fileName, "text/x-python", content.getBytes());
    }

    private static List<Path> codeDirectories() throws IOException {
        try (Stream<Path> paths = Files.list(codeDir)) {
            return paths.toList();
        }
    }
}
