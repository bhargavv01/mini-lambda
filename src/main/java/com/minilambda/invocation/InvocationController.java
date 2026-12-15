package com.minilambda.invocation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The invocation history of a function, newest first. */
@RestController
public class InvocationController {

    private final InvocationService invocationService;

    public InvocationController(InvocationService invocationService) {
        this.invocationService = invocationService;
    }

    @GetMapping("/functions/{name}/invocations")
    public List<InvocationResponse> history(@PathVariable String name,
                                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return invocationService.history(name, limit).stream().map(InvocationResponse::from).toList();
    }
}
