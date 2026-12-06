
package devPilot.backend.services.indexing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.RepositoryRepository;
import devPilot.backend.services.UserService;
import devPilot.backend.services.ai.RagSettings;
import devPilot.backend.services.github.GitHubRateLimiter;
import devPilot.backend.services.github.GithubApiClient;
import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class IndexingService {

    private static final int VECTOR_BATCH_SIZE = 32;
    private static final int PROGRESS_EVERY_N_FILES = 5;

    private final RepositoryRepository repositoryRepository;
    private final UserService userService;
    private final GithubApiClient gitHubApiClient;
    private final CodeFileFilter fileFilter;
    private final CodeChunker codeChunker;
    private final GitHubRateLimiter rateLimiter;

    @Qualifier("geminiVectorStore")
    private final VectorStore geminiVectorStore;

    @Qualifier("ollamaVectorStore")
    private final VectorStore ollamaVectorStore;

    @Value("${app.indexing.max-file-bytes:102400}")
    private long maxFileBytes;

    public Repository startIndexing(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, userId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        if (repo.getIndexStatus() == IndexStatus.INDEXING) {
            throw new BadRequestException("Repository is already being indexed");
        }

        repo.setIndexStatus(IndexStatus.INDEXING);
        repo.setFilesProcessed(0);
        repo.setFilesTotal(0);
        repo.setChunkCount(0);
        repo.setErrorMessage(null);
        repo.setUpdatedAt(Instant.now());

        return repositoryRepository.save(repo);
    }

    @Async("indexingExecutor")
    public void indexAsync(UUID repoId, UUID userId) {
        try {
            doIndex(repoId, userId);
        } catch (Exception ex) {
            log.error("Indexing failed for repo {}", repoId, ex);
            markFailed(repoId, ex.getMessage());
        }
    }

    private void doIndex(UUID repoId, UUID userId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new NotFoundException("Repository not found"));

        String token = userService.decryptAccessToken(
                userService.requiredById(userId));

        Map<String, Object> tree = gitHubApiClient.getRepoTree(
                token, repo.getOwner(), repo.getName(), repo.getDefaultBranch());

        List<String> filePaths = listIndexableFiles(tree);

        // Remove the previous snapshot before writing the new repository index.
        // Both provider stores are cleared so retrieval cannot mix old and new chunks.
        deleteExistingVectors(repoId.toString());

        updateProgress(repoId, filePaths.size(), 0, 0,
                IndexStatus.INDEXING, null);

        List<Document> batch = new ArrayList<>();
        int processed = 0;
        int totalChunks = 0;


        for (String path : filePaths) {
            try {
                String content = gitHubApiClient.getFileContent(
                        token, repo.getOwner(), repo.getName(), path);

                List<Document> chunks = codeChunker.chunkFile(
                        repoId.toString(), path, content);

                batch.addAll(chunks);
                totalChunks += chunks.size();

            } catch (Exception ex) {
                log.warn("Skipping file {} in {}: {}",
                        path, repo.getFullName(), ex.getMessage());
            }

            // Vector-store failures must propagate, not be swallowed.
            if (batch.size() >= VECTOR_BATCH_SIZE) {
                saveBatch(batch);
                batch.clear();
            }

            processed++;

            if (processed % PROGRESS_EVERY_N_FILES == 0
                    || processed == filePaths.size()) {
                updateProgress(repoId, filePaths.size(), processed,
                        totalChunks, IndexStatus.INDEXING, null);
            }

            rateLimiter.pause();
        }


        if (!batch.isEmpty()) {
            saveBatch(batch);
        }

        markReady(repoId, filePaths.size(), processed,
                totalChunks, repo.getFullName());
    }

    private void saveBatch(List<Document> batch) {
        boolean geminiSaved = false;
        boolean ollamaSaved = false;
        RuntimeException geminiFailure = null;
        RuntimeException ollamaFailure = null;

        try {
            geminiVectorStore.add(batch);
            geminiSaved = true;
        } catch (RuntimeException ex) {
            geminiFailure = ex;
            log.warn("Gemini vector indexing failed; Ollama remains available", ex);
        }

        try {
            ollamaVectorStore.add(batch);
            ollamaSaved = true;
        } catch (RuntimeException ex) {
            ollamaFailure = ex;
            log.warn("Ollama vector indexing failed; Gemini remains available", ex);
        }

        if (!geminiSaved && !ollamaSaved) {
            RuntimeException failure = new IllegalStateException(
                    "Both Gemini and Ollama vector indexing failed");
            if (geminiFailure != null) {
                failure.addSuppressed(geminiFailure);
            }
            if (ollamaFailure != null) {
                failure.addSuppressed(ollamaFailure);
            }
            throw failure;
        }
    }

    @SuppressWarnings("unchecked")
    private List<String> listIndexableFiles(Map<String, Object> tree) {
        if (tree == null || tree.get("tree") == null) {
            return List.of();
        }

        List<Map<String, Object>> entries =
                (List<Map<String, Object>>) tree.get("tree");

        return entries.stream()
                .filter(entry -> "blob".equals(String.valueOf(entry.get("type"))))
                .filter(entry -> {
                    String path = String.valueOf(entry.get("path"));
                    long size = entry.get("size") instanceof Number n
                            ? n.longValue() : 0L;

                    return fileFilter.isEligible(path, size, maxFileBytes);
                })
                .map(entry -> String.valueOf(entry.get("path")))
                .toList();
    }

    private void deleteExistingVectors(String repoId) {
        var filter = new FilterExpressionBuilder()
                .eq(RagSettings.METADATA_REPO_ID, repoId)
                .build();

        geminiVectorStore.delete(filter);
        ollamaVectorStore.delete(filter);
    }

    @Transactional
    protected void updateProgress(
            UUID repoId,
            int total,
            int processed,
            int chunks,
            IndexStatus status,
            String error) {

        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setFilesTotal(total);
            repo.setFilesProcessed(processed);
            repo.setChunkCount(chunks);
            repo.setIndexStatus(status);
            repo.setErrorMessage(error);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }

    @Transactional
    protected void markReady(
            UUID repoId,
            int totalFiles,
            int processedFiles,
            int totalChunks,
            String fullName) {

        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.READY);
            repo.setFilesTotal(totalFiles);
            repo.setFilesProcessed(processedFiles);
            repo.setChunkCount(totalChunks);
            repo.setIndexedAt(Instant.now());
            repo.setErrorMessage(null);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });

        log.info("Indexed {} files ({} chunks) for {}",
                processedFiles, totalChunks, fullName);
    }

    @Transactional
    protected void markFailed(UUID repoId, String message) {
        repositoryRepository.findById(repoId).ifPresent(repo -> {
            repo.setIndexStatus(IndexStatus.FAILED);
            repo.setErrorMessage(message != null && message.length() > 2000
                    ? message.substring(0, 2000)
                    : message);
            repo.setUpdatedAt(Instant.now());
            repositoryRepository.save(repo);
        });
    }
}
