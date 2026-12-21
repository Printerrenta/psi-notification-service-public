package lt.printerrental.notifications;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.time.Instant;
import java.util.*;
import lt.printerrental.events.DomainEvent;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;

@SpringBootTest(
    properties = {
      "NEON_AUTH_BASE_URL=https://auth.test/auth",
      "NEON_AUTH_JWKS_URL=https://auth.test/jwks",
      "PUBSUB_SUBSCRIPTION=projects/test/subscriptions/notifications"
    })
@AutoConfigureMockMvc
@Testcontainers
class NotificationIT {
  @Container
  static final PostgreSQLContainer<?> POSTGRES = new lt.printerrental.testing.TestPostgresContainer("postgres:17-alpine");

  @DynamicPropertySource
  static void db(DynamicPropertyRegistry p) {
    p.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    p.add("spring.datasource.username", POSTGRES::getUsername);
    p.add("spring.datasource.password", POSTGRES::getPassword);
  }

  @MockitoBean lt.printerrental.auth.UserIdentityResolver resolver;
  @MockitoBean org.springframework.security.oauth2.jwt.JwtDecoder decoder;
  @Autowired RentalEventConsumer service;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc mvc;

  @BeforeEach
  void clear() {
    jdbc.update("DELETE FROM notifications.notifications");
  }

  @Test
  void duplicateDeliveryIsIdempotentAndCustomerCanOnlyReadOwnNotifications() throws Exception {
    var event =
        new DomainEvent(
            UUID.randomUUID(),
            1,
            "RentalRequestCreated",
            Instant.now(),
            UUID.randomUUID(),
            "alice",
            Map.of());
    service.accept(event);
    service.accept(event);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications.notifications", Long.class))
        .isEqualTo(1);
    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1));
    mvc.perform(get("/api/notifications").with(user("bob").roles("CUSTOMER")))
        .andExpect(jsonPath("$.totalElements").value(0));
    mvc.perform(
            patch("/api/notifications/" + event.eventId() + "/read")
                .with(user("bob").roles("CUSTOMER")))
        .andExpect(status().isForbidden());
    mvc.perform(
            patch("/api/notifications/" + event.eventId() + "/read")
                .with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readAt").isNotEmpty());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"SupplyRequested","SupplyCancelled","MaintenanceDue",
      "SupplyApproved","SupplyRejected","SupplyDelivered"})
  void careEventsHaveOneReceiptAndTheRightAudience(String type) throws Exception {
    boolean customer = Set.of("SupplyApproved","SupplyRejected","SupplyDelivered").contains(type);
    var event = new DomainEvent(UUID.randomUUID(),1,type,Instant.now(),UUID.randomUUID(),
        customer ? "alice" : null,Map.of());
    service.accept(event);
    service.accept(event);
    mvc.perform(get("/api/notifications").with(user("staff").roles("EMPLOYEE")))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.content[0].type").value(type));
    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(jsonPath("$.totalElements").value(customer ? 1 : 0));
    mvc.perform(get("/api/notifications").with(user("bob").roles("CUSTOMER")))
        .andExpect(jsonPath("$.totalElements").value(0));
    mvc.perform(patch("/api/notifications/"+event.eventId()+"/read")
        .with(user("alice").roles("CUSTOMER"))).andExpect(status().is(customer ? 200 : 403));
  }

  /** FR-16b: both monthly reminders reach only the owning customer's self-service list. */
  @Test
  void fr16bReadingRemindersAppearOnlyInOwnersSelfService() throws Exception {
    var contract = UUID.randomUUID();
    for (var day : List.of("2026-04-01T08:00:00Z", "2026-04-05T08:00:00Z")) {
      var reminder = new DomainEvent(UUID.randomUUID(), 1, "MeterReadingReminder",
          Instant.parse(day), contract, "alice",
          Map.of("period", "2026-03", "asOf", "2026-03-31", "deadline", "2026-04-05"));
      service.accept(reminder);
      service.accept(reminder);
    }
    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.content[0].type").value("MeterReadingReminder"))
        .andExpect(jsonPath("$.content[0].aggregateId").value(contract.toString()))
        .andExpect(jsonPath("$.content[0].readAt").isEmpty());
    mvc.perform(get("/api/notifications").with(user("bob").roles("CUSTOMER")))
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void unsupportedVersionIsRejectedWithoutWritingInbox() {
    assertThatThrownBy(
            () ->
                service.accept(
                    new DomainEvent(
                        UUID.randomUUID(),
                        2,
                        "RentalRequestCreated",
                        Instant.now(),
                        UUID.randomUUID(),
                        "alice",
                        Map.of())))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications.notifications", Long.class))
        .isZero();
  }

  @Test
  void staffMarkingCustomerNotificationReadDoesNotMarkItReadForCustomer() throws Exception {
    var event =
        new DomainEvent(
            UUID.randomUUID(),
            1,
            "RentalRequestCreated",
            Instant.now(),
            UUID.randomUUID(),
            "alice",
            Map.of());
    service.accept(event);

    mvc.perform(
            patch("/api/notifications/" + event.eventId() + "/read")
                .with(user("staff-1").roles("EMPLOYEE")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readAt").isNotEmpty());

    mvc.perform(get("/api/notifications").with(user("staff-1").roles("EMPLOYEE")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.content[0].readAt").isNotEmpty());

    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.content[0].readAt").value(org.hamcrest.Matchers.nullValue()));

    mvc.perform(get("/api/notifications").with(user("admin-1").roles("ADMIN")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.content[0].readAt").value(org.hamcrest.Matchers.nullValue()));

    assertThat(
            jdbc.queryForObject(
                "SELECT read_at FROM notifications.notifications WHERE event_id = ?",
                java.sql.Timestamp.class,
                event.eventId()))
        .isNull();

    mvc.perform(
            patch("/api/notifications/" + event.eventId() + "/read")
                .with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readAt").isNotEmpty());

    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].readAt").isNotEmpty());

    assertThat(
            jdbc.queryForObject(
                "SELECT read_at FROM notifications.notifications WHERE event_id = ?",
                java.sql.Timestamp.class,
                event.eventId()))
        .isNotNull();
  }

  @Test
  void legacyOwnerReadAtRemainsVisibleOnlyToOwner() throws Exception {
    var event =
        new DomainEvent(
            UUID.randomUUID(),
            1,
            "RentalRequestCreated",
            Instant.now(),
            UUID.randomUUID(),
            "alice",
            Map.of());
    service.accept(event);
    jdbc.update(
        "UPDATE notifications.notifications SET read_at = now() WHERE event_id = ?",
        event.eventId());

    mvc.perform(get("/api/notifications").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].readAt").isNotEmpty());

    mvc.perform(get("/api/notifications").with(user("staff-1").roles("EMPLOYEE")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.content[0].readAt").value(org.hamcrest.Matchers.nullValue()));
  }

  @Test
  void rejectsExcessivePageNumber() throws Exception {
    mvc.perform(get("/api/notifications").param("page", "10001").with(user("alice").roles("CUSTOMER")))
        .andExpect(status().isBadRequest());
  }

  @Test
  void publicAndNeonAuthenticatedRequestsCannotInjectPushEvents() throws Exception {
    mvc.perform(post("/internal/events").contentType("application/json").content("{}"))
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/internal/events")
                .with(user("admin").roles("ADMIN"))
                .contentType("application/json")
                .content("{}"))
        .andExpect(status().isForbidden());
  }
}
