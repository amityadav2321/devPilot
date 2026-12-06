
package devPilot.backend.config;

import com.google.genai.Client;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;

import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.ai.google.genai.embedding.GoogleGenAiEmbeddingConnectionDetails;
import org.springframework.ai.google.genai.text.GoogleGenAiTextEmbeddingModel;
import org.springframework.ai.google.genai.text.GoogleGenAiTextEmbeddingOptions;

import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;

import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

@Configuration
public class AiProviderConfig {

    // Ollama API connection
    @Bean
    public OllamaApi ollamaApi(
            RestClient.Builder restClientBuilder,
            @Value("${spring.ai.ollama.base-url:http://localhost:11434}") String baseUrl) {

        return OllamaApi.builder()
                .baseUrl(baseUrl)
                .restClientBuilder(restClientBuilder)
                .build();
    }

    // Ollama chat fallback
    @Bean("ollamaChatModel")
    public ChatModel ollamaChatModel(
            OllamaApi ollamaApi,
            @Value("${spring.ai.ollama.chat.model:llama3.2:3b}") String model) {

        return OllamaChatModel.builder()
                .ollamaApi(ollamaApi)
                .options(OllamaChatOptions.builder()
                        .model(model)
                        .build())
                .build();
    }

    // Gemini primary chat
    @Bean("geminiChatModel")
    public ChatModel geminiChatModel(
            @Value("${GOOGLE_API_KEY}") String apiKey,
            @Value("${spring.ai.google.genai.chat.model:gemini-2.5-flash}") String model) {

        Client client = Client.builder()
                .apiKey(apiKey)
                .build();

        return GoogleGenAiChatModel.builder()
                .genAiClient(client)
                .options(GoogleGenAiChatOptions.builder()
                        .model(model)
                        .build())
                .build();
    }

    // Gemini primary embedding
    @Bean("geminiEmbeddingModel")
    public EmbeddingModel geminiEmbeddingModel(
            @Value("${GOOGLE_API_KEY}") String apiKey,
            @Value("${spring.ai.google.genai.embedding.text.model:text-embedding-004}") String model) {

        GoogleGenAiEmbeddingConnectionDetails connectionDetails =
                GoogleGenAiEmbeddingConnectionDetails.builder()
                        .apiKey(apiKey)
                        .build();

        GoogleGenAiTextEmbeddingOptions options =
                GoogleGenAiTextEmbeddingOptions.builder()
                        .model(model)
                        .build();

        return new GoogleGenAiTextEmbeddingModel(
                connectionDetails,
                options
        );
    }

    // Gemini vector store
    // Gemini vector store
    @Bean("geminiVectorStore")
    public VectorStore geminiVectorStore(
            JdbcTemplate jdbcTemplate,
            @Qualifier("geminiEmbeddingModel") EmbeddingModel embeddingModel) {

        return PgVectorStore.builder(jdbcTemplate, embeddingModel)
                .vectorTableName("gemini_vectors")
                .dimensions(768)
                .initializeSchema(true)
                .removeExistingVectorStoreTable(false)
                .build();
    }

    // Ollama vector store
    @Bean("ollamaVectorStore")
    public VectorStore ollamaVectorStore(
            JdbcTemplate jdbcTemplate,
            @Qualifier("ollamaEmbeddingModel") EmbeddingModel embeddingModel) {

        return PgVectorStore.builder(jdbcTemplate, embeddingModel)
                .vectorTableName("ollama_vectors")
                .dimensions(768)
                .initializeSchema(true)
                .removeExistingVectorStoreTable(false)
                .build();
    }
}
