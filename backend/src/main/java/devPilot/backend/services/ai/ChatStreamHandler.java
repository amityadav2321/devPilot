
package devPilot.backend.services.ai;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import devPilot.backend.dto.ChatMessageResponse;
import devPilot.backend.dto.CitationDto;
import devPilot.backend.entity.ChatMessage;
import devPilot.backend.entity.MessageRole;
import devPilot.backend.repository.ChatMessageRepository;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

@Component
@Slf4j
public class ChatStreamHandler {

    private final ChatModel geminiChatModel;
    private final ChatModel ollamaChatModel;
    private final ChatMessageRepository chatMessageRepository;
    private final CitationMapper citationMapper;

    public ChatStreamHandler(
            @Qualifier("geminiChatModel") ChatModel geminiChatModel,
            @Qualifier("ollamaFallbackChatModel") ChatModel ollamaChatModel,
            ChatMessageRepository chatMessageRepository,
            CitationMapper citationMapper) {

        this.geminiChatModel = geminiChatModel;
        this.ollamaChatModel = ollamaChatModel;
        this.chatMessageRepository = chatMessageRepository;
        this.citationMapper = citationMapper;
    }

    public SseEmitter stream(
            UUID sessionId,
            ChatMessageResponse savedUserMessage,
            List<CitationDto> geminiCitations,
            List<CitationDto> ollamaCitations,
            String geminiSystemPrompt,
            String geminiUserPrompt,
            String ollamaSystemPrompt,
            String ollamaUserPrompt) {

        SseEmitter emitter = new SseEmitter(RagSettings.STREAM_TIMEOUT_MS);
        StringBuilder fullReply = new StringBuilder();

        AtomicBoolean geminiProducedToken = new AtomicBoolean(false);
        AtomicReference<List<CitationDto>> selectedCitations =
                new AtomicReference<>(geminiCitations);

        try {
            emitter.send(SseEmitter.event()
                    .name("user_message")
                    .data(savedUserMessage));

            Flux.defer(() -> ChatClient.builder(geminiChatModel)
                            .build()
                            .prompt()
                            .system(geminiSystemPrompt)
                            .user(geminiUserPrompt)
                            .stream()
                            .content())

                    .doOnNext(token -> geminiProducedToken.set(true))

                    .onErrorResume(error -> {
                        if (geminiProducedToken.get()) {
                            return Flux.error(error);
                        }

                        log.warn(
                                "Gemini failed before producing tokens. Switching to Ollama.",
                                error);

                        selectedCitations.set(ollamaCitations);

                        return Flux.defer(() -> ChatClient.builder(ollamaChatModel)
                                .build()
                                .prompt()
                                .system(ollamaSystemPrompt)
                                .user(ollamaUserPrompt)
                                .stream()
                                .content());
                    })

                    .doOnNext(token -> appendToken(emitter, fullReply, token))

                    .doOnError(error -> {
                        log.error("AI chat stream failed", error);
                        emitter.completeWithError(error);
                    })

                    .doOnComplete(() -> completeStream(
                            emitter,
                            sessionId,
                            fullReply,
                            selectedCitations.get()))

                    .subscribe();

        } catch (Exception ex) {
            log.error("Unable to start chat stream", ex);
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    private void appendToken(
            SseEmitter emitter,
            StringBuilder fullReply,
            String token) {

        fullReply.append(token);

        try {
            emitter.send(SseEmitter.event()
                    .name("token")
                    .data(token, MediaType.APPLICATION_JSON));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void completeStream(
            SseEmitter emitter,
            UUID sessionId,
            StringBuilder fullReply,
            List<CitationDto> citations) {

        try {
            ChatMessage assistant = chatMessageRepository.save(
                    ChatMessage.builder()
                            .sessionId(sessionId)
                            .role(MessageRole.ASSISTANT)
                            .content(fullReply.toString())
                            .citations(citationMapper.toJson(citations))
                            .build());

            emitter.send(SseEmitter.event()
                    .name("assistant_message")
                    .data(toMessageResponse(assistant)));

            emitter.send(SseEmitter.event()
                    .name("done")
                    .data("[DONE]"));

            emitter.complete();

        } catch (Exception ex) {
            log.error("Unable to save assistant response", ex);
            emitter.completeWithError(ex);
        }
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
