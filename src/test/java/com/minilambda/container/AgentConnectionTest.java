package com.minilambda.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The test plays the role of docker-java: it reads requests and delivers output. */
@Timeout(10) // a bug here would most likely show as waiting forever
class AgentConnectionTest {

    private static final Duration SHORT = Duration.ofMillis(50);

    private final AgentConnection connection = new AgentConnection();

    @Test
    void sendsOneLineAndReturnsTheAnswer() throws IOException {
        output("{\"result\": 1}\n");

        assertThat(connection.invoke("{\"a\":1}", SHORT)).isEqualTo("{\"result\": 1}");

        byte[] sent = new byte[100];
        int count = connection.requestStream().read(sent);
        assertThat(new String(sent, 0, count)).isEqualTo("{\"a\":1}\n");
    }

    @Test
    void joinsOutputThatArrivesInPieces() {
        output("rea");
        output("dy\nfirst\nsec");
        output("ond\n");

        connection.awaitReady(SHORT);
        assertThat(connection.invoke("{}", SHORT)).isEqualTo("first");
        assertThat(connection.invoke("{}", SHORT)).isEqualTo("second");
    }

    @Test
    void timesOutWhenThereIsNoAnswer() {
        assertThatThrownBy(() -> connection.invoke("{}", SHORT))
                .isInstanceOf(ContainerTimeoutException.class)
                .hasMessageContaining("50 ms");
    }

    @Test
    void reportsACrashWhenTheStreamEnds() {
        connection.onClosed();

        assertThatThrownBy(() -> connection.invoke("{}", SHORT)).isInstanceOf(ContainerCrashedException.class);
    }

    @Test
    void refusesEndlessLines() {
        connection.onOutput(new byte[AgentConnection.MAX_LINE_BYTES + 1]);

        assertThatThrownBy(() -> connection.invoke("{}", SHORT)).isInstanceOf(ContainerCrashedException.class);
    }

    @Test
    void closingEndsTheRequestStream() throws IOException {
        connection.close();

        assertThat(connection.requestStream().read()).isEqualTo(-1);
        assertThat(connection.requestStream().read()).isEqualTo(-1); // and it stays ended
    }

    /** The case in which the JDK's PipedInputStream fails, see RequestStream. */
    @Test
    void acceptsRequestsFromThreadsThatHaveEnded() throws Exception {
        for (String request : new String[]{"1", "2"}) {
            output("ok\n");
            Thread writer = Thread.startVirtualThread(() -> connection.invoke(request, SHORT));
            writer.join();

            assertThat(connection.requestStream().readNBytes(2)).isEqualTo((request + "\n").getBytes());
        }
    }

    private void output(String text) {
        connection.onOutput(text.getBytes());
    }
}
