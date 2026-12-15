package com.minilambda.function;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * HTTP layer for managing functions. It only translates between HTTP and
 * {@link FunctionService}. Errors are turned into responses by ApiExceptionHandler.
 */
@RestController
@RequestMapping("/functions")
public class FunctionController {

    private final FunctionService functionService;

    public FunctionController(FunctionService functionService) {
        this.functionService = functionService;
    }

    /**
     * {@code @ModelAttribute} (not {@code @RequestBody}) because the request is a multipart form:
     * a file plus text fields, rather than a single JSON body.
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<FunctionResponse> create(@Valid @ModelAttribute CreateFunctionRequest request) {
        FunctionEntity created = functionService.create(request);
        // 201 Created, with a Location header pointing at the new function.
        return ResponseEntity
                .created(URI.create("/functions/" + created.getName()))
                .body(FunctionResponse.from(created));
    }

    @GetMapping
    public List<FunctionResponse> list() {
        return functionService.findAll().stream().map(FunctionResponse::from).toList();
    }

    @GetMapping("/{name}")
    public FunctionResponse get(@PathVariable String name) {
        return FunctionResponse.from(functionService.get(name));
    }

    @DeleteMapping("/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String name) {
        functionService.delete(name);
    }
}
