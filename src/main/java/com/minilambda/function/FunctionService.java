package com.minilambda.function;

import com.minilambda.pool.PoolManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Creates, finds and deletes functions.
 *
 * <p>A function lives in two places: a database row and a file on disk. A database transaction
 * cannot roll back a file, so {@code @Transactional} would not keep the two in step. Instead we
 * order the steps so that a crash can only ever leave an unused directory, and never a row
 * whose code is missing:
 * <ul>
 *   <li>create: file first, then row</li>
 *   <li>delete: row first, then file</li>
 * </ul>
 */
@Service
public class FunctionService {

    private static final Logger log = LoggerFactory.getLogger(FunctionService.class);

    private final FunctionRepository repository;
    private final CodeStorage codeStorage;
    private final PoolManager poolManager;

    // Constructor injection: Spring sees the parameters and passes in the matching beans.
    public FunctionService(FunctionRepository repository, CodeStorage codeStorage, PoolManager poolManager) {
        this.repository = repository;
        this.codeStorage = codeStorage;
        this.poolManager = poolManager;
    }

    public FunctionEntity create(CreateFunctionRequest request) {
        UUID codeId = storeCode(request.code());
        try {
            // There is no "does this name exist?" check first: another request could insert the
            // same name between the check and the insert. The UNIQUE constraint has no such gap.
            return repository.saveAndFlush(new FunctionEntity(
                    request.name(), request.handler(), request.memoryMb(), request.timeoutMs(), codeId));
        } catch (DataIntegrityViolationException e) {
            deleteCode(codeId);
            // The request is already validated, so the only constraint left to break is the name.
            throw new FunctionAlreadyExistsException(request.name());
        } catch (RuntimeException e) {
            deleteCode(codeId);
            throw e;
        }
    }

    public List<FunctionEntity> findAll() {
        return repository.findAllByOrderByNameAsc();
    }

    public FunctionEntity get(String name) {
        return repository.findByName(name).orElseThrow(() -> new FunctionNotFoundException(name));
    }

    public void delete(String name) {
        FunctionEntity function = get(name);
        // 0 rows means another request deleted it after our get(), so for us it no longer exists.
        if (repository.deleteRowById(function.getId()) == 0) {
            throw new FunctionNotFoundException(name);
        }
        // After the row, so that no new request can find the function and start a container again.
        // Before the files, because the containers have them mounted.
        poolManager.closePool(function.getId());
        deleteCode(function.getCodeId());
    }

    private UUID storeCode(MultipartFile file) {
        String originalName = file.getOriginalFilename();
        if (originalName == null || !originalName.toLowerCase(Locale.ROOT).endsWith(".py")) {
            throw new InvalidCodeFileException("The code file must be a .py file");
        }
        if (file.isEmpty()) {
            throw new InvalidCodeFileException("The code file is empty");
        }
        // try-with-resources closes the stream even if saving fails.
        try (InputStream code = file.getInputStream()) {
            return codeStorage.save(code);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the uploaded file", e);
        }
    }

    /** A leftover directory wastes a little space but breaks nothing, so we only log it. */
    private void deleteCode(UUID codeId) {
        if (!codeStorage.delete(codeId)) {
            log.warn("Could not delete code directory {}", codeStorage.directoryOf(codeId));
        }
    }
}
