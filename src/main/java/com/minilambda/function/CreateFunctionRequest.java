package com.minilambda.function;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.multipart.MultipartFile;

/**
 * The form fields of POST /functions. Spring matches each form field to the record component
 * with the same name, then checks the constraints because the controller uses {@code @Valid}.
 *
 * @param code      the .py file
 * @param name      unique name, used in URLs
 * @param handler   Python function to call inside the file (default "handler")
 * @param memoryMb  container memory limit (default 128)
 * @param timeoutMs time allowed for one invocation (default 3000)
 */
public record CreateFunctionRequest(

        @NotNull(message = "a .py file is required")
        MultipartFile code,

        @NotNull(message = "is required")
        @Pattern(regexp = "[a-z][a-z0-9-]{0,62}",
                message = "must start with a lowercase letter and contain only lowercase letters, digits and '-' (max 63)")
        String name,

        // Only a plain identifier is allowed, because the agent will look this name up in Python.
        @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_]{0,99}", message = "must be a valid Python function name")
        String handler,

        // Python itself needs memory too, so very small limits would only produce OOM kills.
        @Min(64) @Max(1024)
        Integer memoryMb,

        @Min(100) @Max(60_000)
        Integer timeoutMs
) {
    /**
     * Runs before the fields are assigned, so omitted optional fields get a default. The types
     * are Integer rather than int because int cannot be null, which is how "omitted" looks.
     */
    public CreateFunctionRequest {
        if (handler == null) {
            handler = "handler";
        }
        if (memoryMb == null) {
            memoryMb = 128;
        }
        if (timeoutMs == null) {
            timeoutMs = 3000;
        }
    }
}
