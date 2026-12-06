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
import org.springframework.web.reactive.function.client.WebClientResponseException;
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
                                "Gemini failed before producing tokens. Switching to Ollama. Cause: {}",
                                providerErrorDetails(error),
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
                        String details = providerErrorDetails(error);
                        log.error("AI chat stream failed: {}", details, error);

                        // Keep failures inside the SSE response. Calling
                        // completeWithError() dispatches an async servlet error,
                        // where the JSON @RestControllerAdvice cannot write into
                        // the already-selected text/event-stream response.
                        try {
                            emitter.send(SseEmitter.event()
                                    .name("ai_error")
                                    .data(details));
                        } catch (Exception sendError) {
                            log.debug("Could not send the SSE error event", sendError);
                        } finally {
                            emitter.complete();
                        }
                    })

                    .doOnComplete(() -> completeStream(
                            emitter,
                            sessionId,
                            fullReply,
                            selectedCitations.get()))

                    .subscribe();

        } catch (Exception ex) {
            log.error("Unable to start chat stream", ex);
            try {
                emitter.send(SseEmitter.event()
                        .name("ai_error")
                        .data(providerErrorDetails(ex)));
            } catch (Exception sendError) {
                log.debug("Could not send the SSE startup error event", sendError);
            }
            emitter.complete();
        }

        return emitter;
    }

    private String providerErrorDetails(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof WebClientResponseException responseException) {
                String body = responseException.getResponseBodyAsString();
                if (body != null && !body.isBlank()) {
                    if (body.length() > 1200) {
                        body = body.substring(0, 1200) + "...";
                    }
                    return "AI provider returned HTTP " + responseException.getStatusCode().value()
                            + ": " + body;
                }
                return "AI provider returned HTTP " + responseException.getStatusCode().value()
                        + " " + responseException.getStatusText();
            }
            current = current.getCause();
        }

        String message = error.getMessage();
        return message == null || message.isBlank()
                ? "The AI providers could not generate a response."
                : message;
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
            try {
                emitter.send(SseEmitter.event()
                        .name("ai_error")
                        .data("The response was generated but could not be saved."));
            } catch (Exception sendError) {
                log.debug("Could not send the SSE persistence error event", sendError);
            }
            emitter.complete();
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
