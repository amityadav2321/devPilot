
package devPilot.backend.services;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import devPilot.backend.dto.ChatMessageResponse;
import devPilot.backend.dto.ChatSessionResponse;
import devPilot.backend.dto.CreateChatSessionRequest;
import devPilot.backend.entity.ChatMessage;
import devPilot.backend.entity.ChatSession;
import devPilot.backend.entity.IndexStatus;
import devPilot.backend.entity.MessageRole;
import devPilot.backend.entity.Repository;
import devPilot.backend.exceptions.BadRequestException;
import devPilot.backend.exceptions.NotFoundException;
import devPilot.backend.repository.ChatMessageRepository;
import devPilot.backend.repository.ChatSessionRepository;
import devPilot.backend.services.ai.ChatPromptBuilder;
import devPilot.backend.services.ai.ChatStreamHandler;
import devPilot.backend.services.ai.CitationMapper;
import devPilot.backend.services.ai.CodeContextRetriever;
import devPilot.backend.services.ai.RetrievedContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class ChatService {

    private final ChatSessionRepository chatSessionRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final RepoService repoService;
    private final CodeContextRetriever codeContextRetriever;
    private final ChatPromptBuilder chatPromptBuilder;
    private final ChatStreamHandler chatStreamHandler;
    private final CitationMapper citationMapper;

    @Transactional
    public ChatSessionResponse createSession(
            UUID userId, CreateChatSessionRequest request) {

        Repository repo = repoService.requireOwned(
                request.repositoryId(), userId);

        if (repo.getIndexStatus() != IndexStatus.READY) {
            throw new BadRequestException(
                    "Repository must be indexed before chatting");
        }

        String title = request.title() != null && !request.title().isBlank()
                ? request.title()
                : "Chat with " + repo.getFullName();

        ChatSession session = ChatSession.builder()
                .userId(userId)
                .repositoryId(repo.getId())
                .title(title)
                .build();

        session = chatSessionRepository.save(session);
        return toSessionResponse(session);
    }

    @Transactional(readOnly = true)
    public List<ChatSessionResponse> listSessions(
            UUID userId, UUID repositoryId) {

        repoService.requireOwned(repositoryId, userId);

        return chatSessionRepository
                .findByUserIdAndRepositoryIdOrderByCreatedAtDesc(
                        userId, repositoryId)
                .stream()
                .map(this::toSessionResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ChatMessageResponse> getMessages(
            UUID userId, UUID sessionId) {

        ChatSession session = requireSession(userId, sessionId);

        return chatMessageRepository
                .findBySessionIdOrderByCreatedAtAsc(session.getId())
                .stream()
                .map(this::toMessageResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ChatSession requireSession(UUID userId, UUID sessionId) {

        return chatSessionRepository.findByIdAndUserId(sessionId, userId)
                .orElseThrow(() ->
                        new NotFoundException("Chat session not found"));
    }

    public SseEmitter streamReply(
            UUID userId, UUID sessionId, String userContent) {

        ChatSession session = requireSession(userId, sessionId);

        Repository repo = repoService.requireOwned(
                session.getRepositoryId(), userId);

        if (repo.getIndexStatus() != IndexStatus.READY) {
            throw new BadRequestException(
                    "Repository is not ready for chat");
        }

        // Save user message
        ChatMessage userMessage = chatMessageRepository.save(
                ChatMessage.builder()
                        .sessionId(session.getId())
                        .role(MessageRole.USER)
                        .content(userContent)
                        .build());

        // Retrieve each provider's context independently. A failure in one
        // embedding service must not prevent the other chat provider from working.
        RetrievedContext geminiContext = null;
        RetrievedContext ollamaContext = null;

        try {
            geminiContext = codeContextRetriever.retrieve(
                    repo.getId(), userContent, false);
        } catch (RuntimeException ex) {
            log.warn("Gemini context retrieval failed; trying Ollama context", ex);
        }

        try {
            ollamaContext = codeContextRetriever.retrieve(
                    repo.getId(), userContent, true);
        } catch (RuntimeException ex) {
            log.warn("Ollama context retrieval failed; trying Gemini context", ex);
        }

        if (geminiContext == null && ollamaContext == null) {
            throw new BadRequestException(
                    "Code context is temporarily unavailable from both embedding providers");
        }

        // If one embedding provider is down, reuse the healthy provider's
        // retrieved context for either chat model.
        if (geminiContext == null) {
            geminiContext = ollamaContext;
        }
        if (ollamaContext == null) {
            ollamaContext = geminiContext;
        }

        // Gemini prompts
        String systemPrompt = chatPromptBuilder.systemPrompt(
                repo.getFullName());

        String geminiUserPrompt = chatPromptBuilder.userPrompt(
                geminiContext.contextText(), userContent);

        // Ollama prompts
        String ollamaUserPrompt = chatPromptBuilder.userPrompt(
                ollamaContext.contextText(), userContent);

        // Stream with provider-matched context and citations
        return chatStreamHandler.stream(
                session.getId(),
                toMessageResponse(userMessage),
                geminiContext.citations(),
                ollamaContext.citations(),
                systemPrompt,
                geminiUserPrompt,
                systemPrompt,
                ollamaUserPrompt);
    }

    private ChatSessionResponse toSessionResponse(ChatSession session) {
        return new ChatSessionResponse(
                session.getId(),
                session.getRepositoryId(),
                session.getTitle(),
                session.getCreatedAt());
    }

    private ChatMessageResponse toMessageResponse(ChatMessage message) {
        return new ChatMessageResponse(
                message.getId(),
                message.getRole(),
                message.getContent(),
                citationMapper.fromJson(message.getCitations()),
                message.getCreatedAt());
    }
}
