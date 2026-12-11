package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free unit tests for the knowledge-base creation use case (S16-02 WS1): the tenant scoping of
 * the write, the argument bounds, the unique-name conflict mapping and the skeleton-boot refusal
 * are pinned here without a database; the real PostgreSQL behaviour (the unique constraint, the
 * per-tenant scope, the timestamp round-trip) is pinned by {@code KnowledgeBaseServiceIT}.
 */
class KnowledgeBaseServiceTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final String ACTOR = "test-actor";
  private static final Instant FIXED_INSTANT = Instant.parse("2026-01-02T03:04:05Z");
  private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);

  private KnowledgeBaseRepository knowledgeBaseRepository;
  private KnowledgeBaseService service;

  @BeforeEach
  void setUp() {
    knowledgeBaseRepository = mock(KnowledgeBaseRepository.class);
    service = new KnowledgeBaseService(knowledgeBaseRepository, FIXED_CLOCK);
  }

  @Test
  void the_happy_path_writes_the_row_under_the_verified_tenant_and_returns_the_dto() {
    KnowledgeBaseDto dto = service.create(TENANT, ACTOR, "Demo KB", "nomic-embed-text");

    // The server-issued identity is a fresh UUID (never caller-chosen)...
    assertThat(dto.id()).isNotNull();
    // ...the returned view carries exactly what was written...
    assertThat(dto.name()).isEqualTo("Demo KB");
    assertThat(dto.status()).isEqualTo(KnowledgeBaseService.STATUS_ACTIVE);
    assertThat(dto.createdAt()).isEqualTo(FIXED_INSTANT);
    assertThat(dto.embeddingModel()).isEqualTo("nomic-embed-text");
    // ...under the verified tenant and actor (invariant 1), with the pinned creation status.
    verify(knowledgeBaseRepository)
        .insert(
            eq(dto.id()),
            eq(TENANT),
            eq("Demo KB"),
            eq("nomic-embed-text"),
            eq(KnowledgeBaseService.STATUS_ACTIVE),
            eq(FIXED_INSTANT),
            eq(ACTOR));
  }

  @Test
  void a_null_actor_is_bound_as_a_null_created_by() {
    KnowledgeBaseDto dto = service.create(TENANT, null, "Demo KB", "nomic-embed-text");

    assertThat(dto.id()).isNotNull();
    verify(knowledgeBaseRepository)
        .insert(any(), eq(TENANT), eq("Demo KB"), eq("nomic-embed-text"), any(), any(), isNull());
  }

  @Test
  void a_blank_name_is_rejected_as_an_argument_error_and_never_written() {
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "   ", "nomic-embed-text"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("name");

    verifyNoInteractions(knowledgeBaseRepository);
  }

  @Test
  void an_oversized_name_is_rejected_as_an_argument_error_and_never_written() {
    String oversized = "n".repeat(KnowledgeBaseService.MAX_NAME_LENGTH + 1);

    assertThatThrownBy(() -> service.create(TENANT, ACTOR, oversized, "nomic-embed-text"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("name");

    verifyNoInteractions(knowledgeBaseRepository);
  }

  @Test
  void a_blank_embedding_model_is_rejected_as_an_argument_error_and_never_written() {
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "Demo KB", ""))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("embeddingModel");

    verifyNoInteractions(knowledgeBaseRepository);
  }

  @Test
  void an_oversized_embedding_model_is_rejected_as_an_argument_error_and_never_written() {
    String oversized = "m".repeat(KnowledgeBaseService.MAX_EMBEDDING_MODEL_LENGTH + 1);

    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "Demo KB", oversized))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("embeddingModel");

    verifyNoInteractions(knowledgeBaseRepository);
  }

  @Test
  void a_null_tenant_is_rejected_as_an_argument_error_and_never_written() {
    assertThatThrownBy(() -> service.create(null, ACTOR, "Demo KB", "nomic-embed-text"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenantId");

    verifyNoInteractions(knowledgeBaseRepository);
  }

  @Test
  void a_name_that_already_exists_for_the_tenant_is_a_409_conflict() {
    doThrow(new DataIntegrityViolationException("duplicate key value violates unique constraint"))
        .when(knowledgeBaseRepository)
        .insert(any(), any(), any(), any(), any(), any(), any());

    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "Demo KB", "nomic-embed-text"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            ex -> {
              ResponseStatusException conflict = (ResponseStatusException) ex;
              assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
              assertThat(conflict.getReason()).contains("already exists");
            });
  }

  @Test
  void a_skeleton_boot_without_a_database_is_a_loud_503() {
    KnowledgeBaseService skeleton = new KnowledgeBaseService(null, FIXED_CLOCK);

    assertThatThrownBy(() -> skeleton.create(TENANT, ACTOR, "Demo KB", "nomic-embed-text"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            ex -> {
              ResponseStatusException unavailable = (ResponseStatusException) ex;
              assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            });
  }

  @Test
  void a_null_clock_falls_back_to_the_system_clock() {
    KnowledgeBaseService noClock = new KnowledgeBaseService(knowledgeBaseRepository, null);

    KnowledgeBaseDto dto = noClock.create(TENANT, ACTOR, "Demo KB", "nomic-embed-text");

    // The instant is taken (never null) and handed to the insert verbatim.
    assertThat(dto.createdAt()).isNotNull();
    verify(knowledgeBaseRepository)
        .insert(any(), eq(TENANT), eq("Demo KB"), eq("nomic-embed-text"), any(), any(), eq(ACTOR));
  }
}
