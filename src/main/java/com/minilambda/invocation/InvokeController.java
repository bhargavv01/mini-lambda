package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Runs a function: the JSON body goes to the handler, and its return value is the response. */
@RestController
public class InvokeController {

    private final InvocationService invocationService;

    public InvokeController(InvocationService invocationService) {
        this.invocationService = invocationService;
    }

    /** JsonNode accepts any JSON, because only the function knows what its input looks like. */
    @PostMapping("/invoke/{name}")
    public ResponseEntity<Object> invoke(@PathVariable String name, @RequestBody(required = false) JsonNode body) {
        JsonNode event = body == null ? JsonNodeFactory.instance.objectNode() : body; // no body = {}
        InvocationResult result = invocationService.invoke(name, event);
        InvocationOutcome outcome = result.outcome();

        // The body belongs to the function, so information from the platform goes into headers.
        ResponseEntity.BodyBuilder response = ResponseEntity.status(httpStatus(outcome.status()))
                .header("X-Cold-Start", String.valueOf(result.coldStart()));
        if (result.invocationId() != null) {
            response.header("X-Invocation-Id", String.valueOf(result.invocationId()));
        }
        return response.body(outcome.status() == InvocationStatus.SUCCESS ? outcome.result() : problem(outcome));
    }

    private static ProblemDetail problem(InvocationOutcome outcome) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                httpStatus(outcome.status()), "The function did not return a result");
        problem.setProperty("invocationStatus", outcome.status());
        problem.setProperty("error", outcome.error());
        return problem;
    }

    /**
     * 502 and 504 say "I am only the gateway, and what is behind me failed". That lets a client
     * tell a broken function apart from a broken platform (500).
     */
    private static HttpStatus httpStatus(InvocationStatus status) {
        return switch (status) {
            case SUCCESS -> HttpStatus.OK;
            case FUNCTION_ERROR, OUT_OF_MEMORY, CRASHED -> HttpStatus.BAD_GATEWAY;
            case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case PLATFORM_ERROR -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
