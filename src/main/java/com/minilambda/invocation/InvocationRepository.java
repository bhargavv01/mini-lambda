package com.minilambda.invocation;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface InvocationRepository extends JpaRepository<InvocationEntity, Long> {

    /** Newest first. Ids only ever grow, so the highest id is the newest. */
    List<InvocationEntity> findByFunctionIdOrderByIdDesc(Long functionId, Limit limit);
}
