package com.minilambda.function;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

/**
 * One row of the {@code functions} table. Called FunctionEntity rather than Function to avoid
 * confusion with {@code java.util.function.Function}.
 *
 * <p>There are no setters because a function never changes after it is created.
 */
@Entity
@Table(name = "functions")
public class FunctionEntity {

    // IDENTITY = PostgreSQL generates the id during the INSERT.
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String name;

    /** Name of the Python function to call inside the uploaded file. */
    @Column(nullable = false)
    private String handler;

    @Column(nullable = false)
    private int memoryMb;

    @Column(nullable = false)
    private int timeoutMs;

    /** Directory that holds the code, see {@link CodeStorage}. */
    @Column(nullable = false)
    private UUID codeId;

    @Column(nullable = false)
    private Instant createdAt;

    /** Required by JPA, which creates an empty object and then fills in the fields. */
    protected FunctionEntity() {
    }

    public FunctionEntity(String name, String handler, int memoryMb, int timeoutMs, UUID codeId) {
        this.name = name;
        this.handler = handler;
        this.memoryMb = memoryMb;
        this.timeoutMs = timeoutMs;
        this.codeId = codeId;
        // PostgreSQL stores microseconds but Java's clock can be finer. Truncating here means
        // the POST response shows exactly the same timestamp as a later GET.
        this.createdAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getHandler() {
        return handler;
    }

    public int getMemoryMb() {
        return memoryMb;
    }

    public int getTimeoutMs() {
        return timeoutMs;
    }

    public UUID getCodeId() {
        return codeId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
