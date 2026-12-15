package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;
import com.minilambda.function.FunctionEntity;
import com.minilambda.function.FunctionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Invokes functions and records what happened.
 *
 * <p>{@link #invoke} is deliberately not {@code @Transactional}. A transaction would hold one of
 * the few database connections while the function runs, so a handful of slow functions could block
 * the whole platform.
 *
 * <p>Requests that are turned away with a 429 are not recorded, because the function never ran.
 * Recording them would also mean the most database work exactly when there is too much load.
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
        // JsonNode.toString() writes compact JSON on a single line, as AgentConnection requires.
        CompletedRun run = runner.run(function, event.toString());
        Long id = record(new InvocationEntity(function.getId(), run));
        return new InvocationResult(id, run.coldStart(), run.outcome());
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
