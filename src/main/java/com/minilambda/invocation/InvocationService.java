package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;
import com.minilambda.function.FunctionEntity;
import com.minilambda.function.FunctionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Invokes functions and records what happened.
 *
 * <p>{@link #invoke} is deliberately not {@code @Transactional}. A transaction would hold one of
 * the few database connections while the function runs, so a handful of slow functions could block
 * the whole platform.
 */
@Service
public class InvocationService {

    private static final Logger log = LoggerFactory.getLogger(InvocationService.class);

    private final FunctionService functionService;
    private final FunctionRunner runner;
    private final InvocationRepository repository;

    public InvocationService(FunctionService functionService, FunctionRunner runner, InvocationRepository repository) {
        this.functionService = functionService;
        this.runner = runner;
        this.repository = repository;
    }

    public InvocationResult invoke(String functionName, JsonNode event) {
        FunctionEntity function = functionService.get(functionName);

        Instant startedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
        // nanoTime is for measuring durations. The wall clock can jump when it is synchronised.
        long start = System.nanoTime();
        // JsonNode.toString() writes compact JSON on a single line, as AgentConnection requires.
        InvocationOutcome outcome = runner.run(function, event.toString());
        long durationMs = Duration.ofNanos(System.nanoTime() - start).toMillis();

        boolean coldStart = true; // always, until there is a pool
        Long id = record(new InvocationEntity(function.getId(), startedAt, durationMs, coldStart, outcome));
        return new InvocationResult(id, coldStart, outcome);
    }

    public List<InvocationEntity> history(String functionName, int limit) {
        FunctionEntity function = functionService.get(functionName);
        return repository.findByFunctionIdOrderByIdDesc(function.getId(), Limit.of(limit));
    }

    private Long record(InvocationEntity invocation) {
        try {
            return repository.save(invocation).getId();
        } catch (DataIntegrityViolationException e) {
            // The function was deleted while it ran, so the foreign key has nothing to point to.
            // The caller still gets the result.
            log.info("Invocation not recorded because its function was deleted");
            return null;
        }
    }
}
