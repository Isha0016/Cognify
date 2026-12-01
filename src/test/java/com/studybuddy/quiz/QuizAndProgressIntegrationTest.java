package com.studybuddy.quiz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import com.studybuddy.document.repository.CourseChunkRecord;
import com.studybuddy.document.repository.CourseChunkRepository;
import com.studybuddy.document.repository.DocumentRecord;
import com.studybuddy.document.repository.DocumentRepository;
import com.studybuddy.flashcard.Difficulty;
import com.studybuddy.progress.ProgressService;
import com.studybuddy.progress.dto.RecommendationResponse;
import com.studybuddy.progress.dto.TopicProgressView;
import com.studybuddy.quiz.dto.QuizAnswerSubmission;
import com.studybuddy.quiz.dto.QuizGenerateRequest;
import com.studybuddy.quiz.dto.QuizGenerateResponse;
import com.studybuddy.quiz.dto.QuizSubmitRequest;
import com.studybuddy.quiz.dto.QuizSubmitResponse;

import dev.langchain4j.model.embedding.EmbeddingModel;

@SpringBootTest
@Testcontainers
class QuizAndProgressIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16")
                    .asCompatibleSubstituteFor("postgres"));

    @DynamicPropertySource
    static void vectorStoreProperties(DynamicPropertyRegistry registry) {
        registry.add("studybuddy.database.host", postgres::getHost);
        registry.add("studybuddy.database.port", () -> postgres.getMappedPort(5432));
        registry.add("studybuddy.database.database", postgres::getDatabaseName);
        registry.add("studybuddy.database.username", postgres::getUsername);
        registry.add("studybuddy.database.password", postgres::getPassword);
        registry.add("studybuddy.claude.api-key", () -> "test-placeholder-key");
    }

    @Autowired
    private QuizService quizService;

    @Autowired
    private ProgressService progressService;

    @Autowired
    private CourseChunkRepository courseChunkRepository;

    @Autowired
    private DocumentRepository documentRepository;

    @Autowired
    private EmbeddingModel embeddingModel;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private QuizGenerator quizGenerator;

    @Test
    void generatingSubmittingAndTrackingWeakTopicsWorksEndToEnd() {

        UUID documentId = UUID.randomUUID();
        Instant now = Instant.now();

        String content = "Retrieval augmented generation (RAG) combines a retriever over a "
                + "vector store with a generative language model to ground answers in real documents.";

        documentRepository.insert(new DocumentRecord(
                documentId,
                "rag-notes.pdf",
                "RAG",
                UUID.randomUUID().toString(),
                1,
                "COMPLETED",
                now));

        courseChunkRepository.insertAll(List.of(new CourseChunkRecord(
                UUID.randomUUID(),
                documentId,
                content,
                embeddingModel.embed(content).content().vector(),
                "rag-notes.pdf",
                "RAG",
                0,
                now)));

        when(quizGenerator.generate(any())).thenReturn(new GeneratedQuizBatch(List.of(
                new GeneratedQuizQuestion(
                        "What does RAG combine?",
                        List.of("A retriever and generator", "Two databases"),
                        0),
                new GeneratedQuizQuestion(
                        "What does RAG mitigate?",
                        List.of("Hallucination", "Latency"),
                        0))));

        QuizGenerateResponse generated = quizService.generate(
                new QuizGenerateRequest("RAG", 2, Difficulty.MEDIUM));

        assertThat(generated.questions()).hasSize(2);
        assertThat(generated.questions())
                .allSatisfy(q -> assertThat(q.options()).isNotEmpty());

        Integer questionRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM quiz_questions WHERE quiz_id = ?",
                Integer.class,
                generated.quizId());

        assertThat(questionRows).isEqualTo(2);

        QuizSubmitResponse submitted = quizService.submit(
                generated.quizId(),
                new QuizSubmitRequest(List.of(
                        new QuizAnswerSubmission(
                                generated.questions().get(0).questionId(), 0),
                        new QuizAnswerSubmission(
                                generated.questions().get(1).questionId(), 1))));

        assertThat(submitted.correctCount()).isEqualTo(1);
        assertThat(submitted.totalCount()).isEqualTo(2);
        assertThat(submitted.results())
                .allSatisfy(r -> assertThat(r.correctOptionIndex()).isEqualTo(0));

        Integer attemptRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM quiz_attempts WHERE quiz_id = ?",
                Integer.class,
                generated.quizId());

        assertThat(attemptRows).isEqualTo(1);

        List<TopicProgressView> topics = progressService.getTopics();

        assertThat(topics).anySatisfy(t -> {
            assertThat(t.topic()).isEqualTo("RAG");
            assertThat(t.totalCount()).isEqualTo(2);
            assertThat(t.correctCount()).isEqualTo(1);
        });
    }

    @Test
    void weakTopicBelowMinimumAttemptsIsNotYetClassifiedWeak() {

        UUID documentId = UUID.randomUUID();
        Instant now = Instant.now();

        // Exact query text is intentional for deterministic mock embeddings.
        String content = "course notes about Recursion";

        documentRepository.insert(new DocumentRecord(
                documentId,
                "recursion-notes.txt",
                "Recursion",
                UUID.randomUUID().toString(),
                1,
                "COMPLETED",
                now));

        courseChunkRepository.insertAll(List.of(new CourseChunkRecord(
                UUID.randomUUID(),
                documentId,
                content,
                embeddingModel.embed(content).content().vector(),
                "recursion-notes.txt",
                "Recursion",
                0,
                now)));

        when(quizGenerator.generate(any())).thenReturn(new GeneratedQuizBatch(List.of(
                new GeneratedQuizQuestion(
                        "What is recursion?",
                        List.of("Self-calling function", "A loop"),
                        0))));

        QuizGenerateResponse generated = quizService.generate(
                new QuizGenerateRequest("Recursion", 1, Difficulty.EASY));

        // Answer incorrectly — 0% accuracy, but only 1 attempt.
        quizService.submit(
                generated.quizId(),
                new QuizSubmitRequest(List.of(
                        new QuizAnswerSubmission(
                                generated.questions().get(0).questionId(), 1))));

        List<TopicProgressView> weakTopics = progressService.getWeakTopics();

        assertThat(weakTopics)
                .noneSatisfy(t -> assertThat(t.topic()).isEqualTo("Recursion"));
    }

    @Test
    void recommendationExplainsItsChoiceOnceEnoughDataExists() {

        UUID documentId = UUID.randomUUID();
        Instant now = Instant.now();

        // Exact query text is intentional for deterministic mock embeddings.
        String content = "course notes about Algorithms";

        documentRepository.insert(new DocumentRecord(
                documentId,
                "algorithms-notes.txt",
                "Algorithms",
                UUID.randomUUID().toString(),
                1,
                "COMPLETED",
                now));

        courseChunkRepository.insertAll(List.of(new CourseChunkRecord(
                UUID.randomUUID(),
                documentId,
                content,
                embeddingModel.embed(content).content().vector(),
                "algorithms-notes.txt",
                "Algorithms",
                0,
                now)));

        List<GeneratedQuizQuestion> fiveWrongQuestions = List.of(
                new GeneratedQuizQuestion("Q1", List.of("Right", "Wrong"), 0),
                new GeneratedQuizQuestion("Q2", List.of("Right", "Wrong"), 0),
                new GeneratedQuizQuestion("Q3", List.of("Right", "Wrong"), 0),
                new GeneratedQuizQuestion("Q4", List.of("Right", "Wrong"), 0),
                new GeneratedQuizQuestion("Q5", List.of("Right", "Wrong"), 0));

        when(quizGenerator.generate(any()))
                .thenReturn(new GeneratedQuizBatch(fiveWrongQuestions));

        QuizGenerateResponse generated = quizService.generate(
                new QuizGenerateRequest("Algorithms", 5, Difficulty.HARD));

        // Answer all 5 incorrectly to meet the minimum-attempt requirement.
        List<QuizAnswerSubmission> allWrong = generated.questions().stream()
                .map(q -> new QuizAnswerSubmission(q.questionId(), 1))
                .toList();

        quizService.submit(
                generated.quizId(),
                new QuizSubmitRequest(allWrong));

        RecommendationResponse recommendation = progressService.getRecommendation();

        assertThat(recommendation.topic()).isEqualTo("Algorithms");
        assertThat(recommendation.reason()).isNotBlank();
    }
}