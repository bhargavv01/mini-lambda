package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.minilambda.function.FunctionService;
import com.minilambda.pool.PoolManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End to end: uploads real Python code and runs it in real containers. This is where we find out
 * whether the limits work, because no fake could tell us that.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class InvocationApiTest {

    private static final String IMAGE = "mini-lambda-runtime:test";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @TempDir
    static Path codeDir;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        // Build the image from the current files, so the tests never use an outdated one.
        new ImageFromDockerfile(IMAGE, false).withDockerfile(Path.of("runtime/Dockerfile")).get();
        registry.add("mini-lambda.container.image", () -> IMAGE);
        registry.add("mini-lambda.container.start-timeout", () -> "5s");
        registry.add("mini-lambda.code-dir", () -> codeDir);
    }

    @Autowired
    MockMvc mockMvc;

    @Autowired
    FunctionService functionService;

    @Autowired
    DockerClient docker;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    PoolManager poolManager;

    /** Runs after every test, and so covers success, errors, timeouts and crashes. */
    @AfterEach
    void deletingAllFunctionsLeavesNoContainerBehind() {
        functionService.findAll().forEach(function -> functionService.delete(function.getName()));
        assertThat(containers()).isEmpty();
    }

    /** Ids of the containers that really exist, according to Docker. See the test application.yml for the label. */
    private List<String> containers() {
        return docker.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of("mini-lambda.instance", "test")).exec()
                .stream().map(container -> container.getId()).toList();
    }

    /** The import runs once per container, so this id tells the containers apart. */
    private static final String CONTAINER_ID_FUNCTION = """
            import time, uuid
            container = str(uuid.uuid4())

            def handler(event):
                time.sleep(event.get("sleep", 0))
                return {"container": container, "echo": event.get("n")}
            """;

    @Test
    void warmCallsReuseTheContainerAndSkipTheImport() throws Exception {
        upload("warm", CONTAINER_ID_FUNCTION);

        MockHttpServletResponse first = invoke("warm", "{}");
        MockHttpServletResponse second = invoke("warm", "{}");

        assertThat(first.getHeader("X-Cold-Start")).isEqualTo("true");
        assertThat(second.getHeader("X-Cold-Start")).isEqualTo("false");
        assertThat(json(second).get("container")).isEqualTo(json(first).get("container"));
        assertThat(latestInvocation("warm").get("coldStart").asBoolean()).isFalse();
        assertThat(containers()).hasSize(1);
    }

    /** The limit is 5 containers and 50 waiting requests, see the test application.yml. */
    @Test
    void fiftyParallelInvocationsShareAtMostFiveContainers() throws Exception {
        upload("busy", CONTAINER_ID_FUNCTION);

        List<MockHttpServletResponse> responses = invokeInParallel("busy", 50, i -> "{\"n\": " + i + "}");

        Set<String> usedContainers = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            assertThat(responses.get(i).getStatus()).isEqualTo(200);
            assertThat(json(responses.get(i)).get("echo").asInt()).as("everybody gets their own result").isEqualTo(i);
            usedContainers.add(json(responses.get(i)).get("container").asText());
        }
        long coldStarts = responses.stream().filter(r -> "true".equals(r.getHeader("X-Cold-Start"))).count();
        assertThat(usedContainers).hasSizeBetween(1, 5);
        assertThat(coldStarts).isEqualTo(usedContainers.size());
        assertThat(containers()).hasSize(usedContainers.size());
        assertThat(json(mockMvc.perform(get("/functions/busy/invocations?limit=100")).andReturn().getResponse())).hasSize(50);
    }

    @Test
    void requestsBeyondTheQueueGet429() throws Exception {
        upload("slow", CONTAINER_ID_FUNCTION);

        // Slow enough that all 60 requests arrive before the first one is finished.
        List<MockHttpServletResponse> responses = invokeInParallel("slow", 60, i -> "{\"sleep\": 1}");

        assertThat(responses).filteredOn(r -> r.getStatus() == 200).hasSize(55);
        assertThat(responses).filteredOn(r -> r.getStatus() == 429).hasSize(5);
    }

    @Test
    void scalesToZeroAndBackUp() throws Exception {
        upload("rare", CONTAINER_ID_FUNCTION);
        invoke("rare", "{}");
        assertThat(containers()).hasSize(1);

        // The same as when the reaper finds a container that has been idle for long enough.
        ReflectionTestUtils.invokeMethod(poolManager.poolOf(functionService.get("rare")), "stopIdle", Duration.ZERO);
        assertThat(containers()).isEmpty();

        MockHttpServletResponse response = invoke("rare", "{}");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-Cold-Start")).isEqualTo("true");
    }

    @Test
    void replacesTheContainerAfterATimeoutButNotAfterAnException() throws Exception {
        upload("moody", """
                import time

                def handler(event):
                    if event == "raise":
                        raise ValueError("no")
                    if event == "hang":
                        time.sleep(60)
                """, "1000", "128");

        invoke("moody", "1");
        assertThat(invoke("moody", "\"raise\"").getHeader("X-Cold-Start")).isEqualTo("false");
        assertThat(invoke("moody", "2").getHeader("X-Cold-Start")).isEqualTo("false");
        assertThat(invoke("moody", "\"hang\"").getStatus()).isEqualTo(504);
        assertThat(containers()).isEmpty();
        assertThat(invoke("moody", "3").getHeader("X-Cold-Start")).isEqualTo("true");
    }

    @Test
    void replacesAContainerThatDiedWhileIdle() throws Exception {
        upload("fragile", CONTAINER_ID_FUNCTION);
        invoke("fragile", "{}");

        docker.killContainerCmd(containers().getFirst()).exec();
        Thread.sleep(500); // until the closed connection has been noticed

        MockHttpServletResponse response = invoke("fragile", "{}");
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader("X-Cold-Start")).isEqualTo("true");
        assertThat(containers()).hasSize(1);
    }

    private List<MockHttpServletResponse> invokeInParallel(String name, int count, IntFunction<String> event)
            throws Exception {
        List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < count; i++) {
                String body = event.apply(i);
                futures.add(executor.submit(() -> invoke(name, body)));
            }
        }
        List<MockHttpServletResponse> responses = new ArrayList<>();
        for (Future<MockHttpServletResponse> future : futures) {
            responses.add(future.get());
        }
        return responses;
    }

    @Test
    void returnsTheResultAndRecordsTheInvocation() throws Exception {
        upload("hello", """
                def handler(event):
                    print("hi", event["name"])
                    return {"message": "Hello " + event["name"] + " ✓"}
                """);

        MockHttpServletResponse response = invoke("hello", "{\"name\": \"Zoë\"}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(json(response).get("message").asText()).isEqualTo("Hello Zoë ✓");
        assertThat(response.getHeader("X-Cold-Start")).isEqualTo("true");

        JsonNode invocation = latestInvocation("hello");
        assertThat(invocation.get("id").asText()).isEqualTo(response.getHeader("X-Invocation-Id"));
        assertThat(invocation.get("status").asText()).isEqualTo("SUCCESS");
        assertThat(invocation.get("logs").asText()).isEqualTo("hi Zoë\n");
        assertThat(invocation.get("error").isNull()).isTrue();
        assertThat(invocation.get("durationMs").asLong()).isPositive();
    }

    @Test
    void acceptsAnyJsonAndNoBodyAtAll() throws Exception {
        upload("echo", "def handler(event): return event");

        assertThat(invoke("echo", "[1, \"two\\nlines\", null]").getContentAsString())
                .isEqualTo("[1,\"two\\nlines\",null]");
        assertThat(invoke("echo", "null").getContentAsString()).isEqualTo("null");
        assertThat(mockMvc.perform(post("/invoke/echo")).andReturn().getResponse().getContentAsString())
                .isEqualTo("{}");
    }

    @Test
    void recordsExceptionsWithTracebackAndLogs() throws Exception {
        upload("broken", """
                def handler(event):
                    print("before")
                    return 1 / 0
                """);

        MockHttpServletResponse response = invoke("broken", "{}");

        assertThat(response.getStatus()).isEqualTo(502);
        assertThat(json(response).get("error").asText()).contains("ZeroDivisionError").doesNotContain("agent.py");
        assertThat(latestInvocation("broken").get("status").asText()).isEqualTo("FUNCTION_ERROR");
        assertThat(latestInvocation("broken").get("logs").asText()).isEqualTo("before\n");
    }

    @Test
    void reportsCodeThatCannotBeLoaded() throws Exception {
        upload("syntax", "def handler(event) return 1");
        assertThat(json(invoke("syntax", "{}")).get("error").asText()).contains("SyntaxError");

        upload("missing", "def other(event): return 1");
        assertThat(json(invoke("missing", "{}")).get("error").asText()).contains("no function called 'handler'");
    }

    @Test
    void reportsResultsThatAreNotJson() throws Exception {
        upload("set", "def handler(event): return {1, 2}");
        assertThat(json(invoke("set", "{}")).get("error").asText()).contains("not JSON serializable");
    }

    @Test
    void stopsFunctionsThatTakeTooLong() throws Exception {
        upload("loop", "def handler(event):\n    while True: pass", "500", "64");

        MockHttpServletResponse response = invoke("loop", "{}");

        assertThat(response.getStatus()).isEqualTo(504);
        JsonNode invocation = latestInvocation("loop");
        assertThat(invocation.get("status").asText()).isEqualTo("TIMEOUT");
        assertThat(invocation.get("error").asText()).contains("500 ms");
        assertThat(containers()).isEmpty();
    }

    @Test
    void stopsCodeThatHangsWhileItIsImported() throws Exception {
        upload("slow-import", "import time\ntime.sleep(60)\ndef handler(event): return 1");

        assertThat(invoke("slow-import", "{}").getStatus()).isEqualTo(504);
        assertThat(latestInvocation("slow-import").get("error").asText()).contains("did not start");
    }

    @Test
    void recordsOutOfMemory() throws Exception {
        upload("hungry", "def handler(event): return len(bytearray(500 * 1024 * 1024))", "10000", "64");

        assertThat(invoke("hungry", "{}").getStatus()).isEqualTo(502);
        assertThat(latestInvocation("hungry").get("status").asText()).isEqualTo("OUT_OF_MEMORY");
    }

    @Test
    void recordsCrashes() throws Exception {
        upload("exits", "import os\ndef handler(event): os._exit(3)");
        assertThat(invoke("exits", "{}").getStatus()).isEqualTo(502);
        assertThat(latestInvocation("exits").get("status").asText()).isEqualTo("CRASHED");

        upload("exits-early", "import os\nos._exit(3)");
        assertThat(invoke("exits-early", "{}").getStatus()).isEqualTo(502);
        assertThat(latestInvocation("exits-early").get("status").asText()).isEqualTo("CRASHED");
    }

    @Test
    void isolatesTheFunction() throws Exception {
        upload("escape", """
                import os, socket

                def attempt(action):
                    try:
                        action()
                        return "allowed"
                    except OSError as e:
                        return "blocked"

                def handler(event):
                    with open("/proc/self/status") as f:
                        status = dict(line.split(":", 1) for line in f)
                    return {
                        "internet": attempt(lambda: socket.create_connection(("1.1.1.1", 53), timeout=1)),
                        "interfaces": [name for _, name in socket.if_nameindex()],
                        "writeRoot": attempt(lambda: open("/agent/agent.py", "a")),
                        "writeCode": attempt(lambda: open("/function/function.py", "a")),
                        "writeTmp": attempt(lambda: open("/tmp/x", "w")),
                        "uid": os.getuid(),
                        "capabilities": status["CapBnd"].strip(),
                        "noNewPrivileges": status["NoNewPrivs"].strip(),
                    }
                """);

        JsonNode result = json(invoke("escape", "{}"));

        assertThat(result.get("internet").asText()).isEqualTo("blocked");
        assertThat(result.get("interfaces").toString()).contains("\"lo\"").doesNotContain("eth");
        assertThat(result.get("writeRoot").asText()).isEqualTo("blocked");
        assertThat(result.get("writeCode").asText()).isEqualTo("blocked");
        assertThat(result.get("writeTmp").asText()).isEqualTo("allowed");
        assertThat(result.get("uid").asInt()).isEqualTo(1000);
        assertThat(result.get("capabilities").asText()).isEqualTo("0000000000000000");
        assertThat(result.get("noNewPrivileges").asText()).isEqualTo("1");
    }

    @Test
    void limitsTheNumberOfProcesses() throws Exception {
        upload("bomb", """
                import subprocess

                def handler(event):
                    children = []
                    try:
                        for _ in range(200):
                            children.append(subprocess.Popen(["sleep", "30"]))
                    except OSError:
                        pass
                    return len(children)
                """, "20000", "256");

        assertThat(json(invoke("bomb", "{}")).asInt()).isBetween(1, 63);
    }

    @Test
    void keepsLoggingModuleOutputAndSurvivesUnstorableCharacters() throws Exception {
        upload("logger", """
                import logging
                logging.basicConfig(level=logging.INFO)

                def handler(event):
                    logging.info("via logging")
                    print("zero \\0 half emoji \\ud83d end")
                    print("x" * 100_000)
                """);

        MockHttpServletResponse response = invoke("logger", "{}");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEqualTo("null"); // the handler returned None
        String logs = latestInvocation("logger").get("logs").asText();
        assertThat(logs).contains("via logging", "zero ? half emoji ? end").endsWith("[logs truncated]");
        assertThat(logs.length()).isLessThan(70_000);
    }

    @Test
    void historyIsNewestFirstAndLimited() throws Exception {
        upload("count", "def handler(event): print(event)");
        for (int i = 1; i <= 3; i++) {
            invoke("count", String.valueOf(i));
        }

        JsonNode history = json(mockMvc.perform(get("/functions/count/invocations?limit=2")).andReturn().getResponse());

        assertThat(history).hasSize(2);
        assertThat(history.get(0).get("logs").asText()).isEqualTo("3\n");
        assertThat(history.get(1).get("logs").asText()).isEqualTo("2\n");
        mockMvc.perform(get("/functions/count/invocations?limit=0")).andExpect(status().isBadRequest());
    }

    @Test
    void unknownFunctionsAndInvalidJsonAreRejected() throws Exception {
        assertThat(invoke("nope", "{}").getStatus()).isEqualTo(404);
        mockMvc.perform(get("/functions/nope/invocations")).andExpect(status().isNotFound());

        upload("echo", "def handler(event): return event");
        assertThat(invoke("echo", "{broken").getStatus()).isEqualTo(400);
    }

    @Test
    void deletingAFunctionWhileItRunsStillReturnsTheResult() throws Exception {
        upload("slow", "import time\ndef handler(event):\n    time.sleep(2)\n    return 1", "10000", "64");
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<MockHttpServletResponse> response = executor.submit(() -> invoke("slow", "{}"));
            Thread.sleep(1500); // the container is now starting or running
            mockMvc.perform(delete("/functions/slow")).andExpect(status().isNoContent());

            assertThat(response.get().getStatus()).isEqualTo(200);
            assertThat(response.get().getHeader("X-Invocation-Id")).isNull();
        }
    }

    private void upload(String name, String code) throws Exception {
        upload(name, code, "5000", "128");
    }

    private void upload(String name, String code, String timeoutMs, String memoryMb) throws Exception {
        mockMvc.perform(multipart("/functions")
                        .file(new MockMultipartFile("code", "code.py", "text/x-python", code.getBytes("UTF-8")))
                        .param("name", name)
                        .param("timeoutMs", timeoutMs)
                        .param("memoryMb", memoryMb))
                .andExpect(status().isCreated());
    }

    private MockHttpServletResponse invoke(String name, String event) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(
                        post("/invoke/" + name).contentType(MediaType.APPLICATION_JSON).content(event))
                .andReturn().getResponse();
        response.setCharacterEncoding("UTF-8");
        return response;
    }

    private JsonNode latestInvocation(String name) throws Exception {
        return json(mockMvc.perform(get("/functions/" + name + "/invocations")).andReturn().getResponse()).get(0);
    }

    private JsonNode json(MockHttpServletResponse response) throws Exception {
        return objectMapper.readTree(response.getContentAsByteArray());
    }
}
