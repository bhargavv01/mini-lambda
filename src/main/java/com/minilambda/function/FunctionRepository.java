package com.minilambda.function;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * Database access. We only write the interface: Spring Data generates the implementation at
 * startup and derives the SQL of the first two methods from their names.
 */
public interface FunctionRepository extends JpaRepository<FunctionEntity, Long> {

    Optional<FunctionEntity> findByName(String name);

    List<FunctionEntity> findAllByOrderByNameAsc();

    /**
     * Deletes the row and returns how many rows were removed (0 or 1). If two requests delete
     * the same function at once, the database gives 1 to exactly one of them.
     *
     * <p>{@code @Modifying} marks the query as a write. Custom write queries need a transaction,
     * and unlike {@code save()} they do not get one by default.
     */
    @Transactional
    @Modifying
    @Query("delete from FunctionEntity f where f.id = :id")
    int deleteRowById(Long id);
}
