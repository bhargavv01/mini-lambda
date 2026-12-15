package com.minilambda.invocation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** One row of the {@code invocations} table. Written once, when the invocation has ended. */
@Entity
@Table(name = "invocations")
public class InvocationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Just the id instead of a @ManyToOne FunctionEntity: we never need to navigate from an
    // invocation to its function, and this way no lazy loading can surprise us.
    @Column(nullable = false)
    private Long functionId;

    @Column(nullable = false)
    private Instant startedAt;

    @Column(nullable = false)
    private long durationMs;

    @Column(nullable = false)
    private boolean coldStart;

    // STRING stores the name. The default stores the position in the enum, so inserting a new
    // status in the middle would silently change the meaning of old rows.
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private InvocationStatus status;

    private String error;

    private String logs;

    /** Required by JPA. */
    protected InvocationEntity() {
    }

    public InvocationEntity(Long functionId, Instant startedAt, long durationMs, boolean coldStart,
                            InvocationOutcome outcome) {
        this.functionId = functionId;
        this.startedAt = startedAt;
        this.durationMs = durationMs;
        this.coldStart = coldStart;
        this.status = outcome.status();
        this.error = storable(outcome.error());
        this.logs = storable(outcome.logs());
    }

    /**
     * Functions can print anything, but PostgreSQL cannot store every Java string: it rejects
     * the zero character and incomplete emoji (half of a two-part character). Without this,
     * print("\0") would make recording the invocation fail. Encoding to UTF-8 and back
     * replaces incomplete characters with '?'.
     */
    private static String storable(String text) {
        if (text == null) {
            return null;
        }
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8).replace('\0', '?');
    }

    public Long getId() {
        return id;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public boolean isColdStart() {
        return coldStart;
    }

    public InvocationStatus getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    public String getLogs() {
        return logs;
    }
}
