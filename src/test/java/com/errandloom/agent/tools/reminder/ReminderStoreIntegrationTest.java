package com.errandloom.agent.tools.reminder;

import com.errandloom.agent.core.Tool;
import com.errandloom.agent.storage.AgentDatabase;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "ERRANDLOOM_REMINDERS_TEST", matches = "1")
class ReminderStoreIntegrationTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final ZoneId ZONE = ZoneId.of("Europe/Berlin");
    private static final Instant NOW = Instant.parse("2026-03-28T07:00:00Z");
    private final AgentDatabase database = AgentDatabase.fromEnvironment();

    @TempDir
    Path workspace;

    @Test
    void confirmsPersistenceAndCancellationAreScopedToTheWorkspace() throws IOException {
        String scope = workspace.toRealPath().toString();
        var clock = Clock.fixed(NOW, ZONE);
        var input = Map.of("message", "Перезвонить", "at", "2026-03-28T09:00:00+01:00", "repeat", "weekly");
        var denied = new ReminderTools(database, scope, clock, (a, b) -> false).tools();
        assertThrows(Tool.Rejected.class, () -> denied.getFirst().execute(input));
        var store = new ReminderStore(database, scope);
        assertTrue(store.list(2).isEmpty());

        var tools = new ReminderTools(database, scope, clock, (a, b) -> true).tools();
        String id = JSON.readTree(tools.getFirst().execute(input)).path("id").asText();
        var other = new ReminderTools(database, scope + "-other", clock, (a, b) -> true).tools();
        assertThrows(Tool.Rejected.class, () -> other.getLast().execute(Map.of("id", id)));
        assertEquals(id, JSON.readTree(tools.get(1).execute(Map.of())).at("/reminders/0/id").asText());
        assertEquals(id, JSON.readTree(tools.getLast().execute(Map.of("id", id))).path("cancelled").asText());
        assertTrue(store.find(UUID.fromString(id)).isEmpty());
    }

    @Test
    void retriesAnUndeliveredReminderAndKeepsTheRecurringLocalHour() throws IOException {
        var store = new ReminderStore(database, workspace.toRealPath().toString());
        var due = Instant.parse("2026-03-28T08:00:00Z");
        var saved = store.insert(new Reminder(UUID.randomUUID(), "Бег", due, Reminder.Repeat.DAILY,
                LocalTime.of(9, 0), ZONE));
        assertFalse(store.deliverNext(NOW, reminder -> {}));
        assertThrows(IOException.class, () -> store.deliverNext(due, reminder -> {
            throw new IOException("Fixture output failed");
        }));
        assertEquals(due, store.find(saved.id()).orElseThrow().due());
        assertTrue(store.deliverNext(due, reminder -> assertEquals("Бег", reminder.message())));
        assertEquals(Instant.parse("2026-03-29T07:00:00Z"), store.find(saved.id()).orElseThrow().due());
        assertTrue(store.deliverNext(Instant.parse("2026-04-04T08:00:00Z"), reminder -> {}));
        assertEquals(Instant.parse("2026-04-05T07:00:00Z"), store.find(saved.id()).orElseThrow().due());
        store.cancel(saved.id());
    }

    @Test
    void deliversASinglePendingRowEvenWithTwoConsumers() throws Exception {
        String scope = workspace.toRealPath().toString();
        var store = new ReminderStore(database, scope);
        var row = store.insert(new Reminder(UUID.randomUUID(), "Один раз", NOW, Reminder.Repeat.ONCE,
                LocalTime.of(8, 0), ZONE));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var workers = Executors.newSingleThreadExecutor()) {
            var first = workers.submit(() -> store.deliverNext(NOW, reminder -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IOException(exception);
                }
            }));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse(new ReminderStore(database, scope).deliverNext(NOW, reminder -> {
                    throw new AssertionError("A second consumer received the same reminder");
                }));
            } finally {
                release.countDown();
            }
            assertTrue(first.get(5, TimeUnit.SECONDS));
        }
        assertTrue(store.find(row.id()).isEmpty());
    }

    @Test
    void watcherPrintsAnOverdueReminderWithoutPollingAModel() throws Exception {
        String scope = workspace.toRealPath().toString();
        var store = new ReminderStore(database, scope);
        var row = store.insert(new Reminder(UUID.randomUUID(), "Пора на встречу", NOW, Reminder.Repeat.ONCE,
                LocalTime.of(8, 0), ZONE));
        var buffer = new ByteArrayOutputStream();
        var failure = new AtomicReference<IOException>();
        try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            var watcher = Thread.startVirtualThread(() -> {
                try {
                    ReminderWatch.run(database, scope, out);
                } catch (IOException exception) {
                    failure.set(exception);
                }
            });
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (store.find(row.id()).isPresent() && watcher.isAlive() && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                }
                assertTrue(store.find(row.id()).isEmpty());
            } finally {
                watcher.interrupt();
                watcher.join(2000);
            }
        }
        assertNull(failure.get());
        assertTrue(buffer.toString(StandardCharsets.UTF_8).contains("Пора на встречу"));
    }
}
