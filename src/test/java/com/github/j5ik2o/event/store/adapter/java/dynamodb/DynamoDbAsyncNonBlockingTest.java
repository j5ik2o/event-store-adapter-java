package com.github.j5ik2o.event.store.adapter.java.dynamodb;

import static org.junit.jupiter.api.Assertions.*;

import com.github.j5ik2o.event.store.adapter.java.core.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.dynamodb.DynamoDbAsyncClient;
import software.amazon.awssdk.services.dynamodb.model.*;

class DynamoDbAsyncNonBlockingTest {
  private static final String SDK_THREAD = "dynamodb-sdk-completion";
  private static final DynamoDbTableConfig TABLES = DynamoDbTableConfigTest.names().build();
  private static final AggregateId AID = AggregateId.of("A", "x");

  private static BatchGetItemResponse initialized() {
    Map<String, List<Map<String, AttributeValue>>> items = new LinkedHashMap<>();
    for (String table : List.of("journal", "snapshot", "head")) {
      Map<String, AttributeValue> item = new LinkedHashMap<>();
      item.put("aid", AttributeValue.fromS("__config__"));
      if (!table.equals("head")) {
        item.put(table.equals("journal") ? "seq_nr" : "skey", AttributeValue.fromN("0"));
      }
      item.put("store_id", AttributeValue.fromS("unit-store"));
      item.put("layout_version", AttributeValue.fromN("1"));
      items.put(table, List.of(item));
    }
    return BatchGetItemResponse.builder().responses(items).build();
  }

  private static final class PendingSdk {
    final CompletableFuture<TransactWriteItemsResponse> write = new CompletableFuture<>();
    final CompletableFuture<QueryResponse> query = new CompletableFuture<>();
    final CompletableFuture<BatchGetItemResponse> snapshotRead = new CompletableFuture<>();
    final AtomicBoolean ready = new AtomicBoolean();
    final AsyncEventStore<String, String> store;

    PendingSdk() {
      DynamoDbAsyncClient client =
          new DynamoDbAsyncClient() {
            @Override
            public CompletableFuture<BatchGetItemResponse> batchGetItem(
                BatchGetItemRequest request) {
              return ready.get() ? snapshotRead : CompletableFuture.completedFuture(initialized());
            }

            @Override
            public CompletableFuture<TransactWriteItemsResponse> transactWriteItems(
                TransactWriteItemsRequest request) {
              return write;
            }

            @Override
            public CompletableFuture<QueryResponse> query(QueryRequest request) {
              return query;
            }

            @Override
            public String serviceName() {
              return "dynamodb";
            }

            @Override
            public void close() {}
          };
      store =
          DynamoDbEventStore.createAsync(
                  client,
                  TABLES,
                  EventStoreConfig.<String, String>builder()
                      .payloadSerializer(JsonPayloadSerializer.of(String.class))
                      .snapshotSerializer(JsonPayloadSerializer.of(String.class))
                      .build())
              .join();
      ready.set(true);
    }
  }

  private static <R, T> T assertReturnsBeforeSdkAndContinuesOnSdkThread(
      Supplier<CompletableFuture<T>> call, CompletableFuture<R> sdk, R response) throws Exception {
    CompletableFuture<T> result =
        assertTimeoutPreemptively(Duration.ofSeconds(5), call::get, "the call blocked the caller");
    assertFalse(result.isDone(), "the future completed before the SDK responded");
    AtomicReference<String> continuation = new AtomicReference<>();
    CompletableFuture<T> observed =
        result.whenComplete((value, failure) -> continuation.set(Thread.currentThread().getName()));
    ExecutorService executor =
        Executors.newSingleThreadExecutor(task -> new Thread(task, SDK_THREAD));
    T value;
    boolean terminated;
    try {
      executor.submit(() -> sdk.complete(response)).get(5, TimeUnit.SECONDS);
      value = observed.get(5, TimeUnit.SECONDS);
      assertEquals(SDK_THREAD, continuation.get());
    } finally {
      executor.shutdown();
      try {
        terminated = executor.awaitTermination(5, TimeUnit.SECONDS);
        if (!terminated) {
          executor.shutdownNow();
        }
      } catch (InterruptedException e) {
        executor.shutdownNow();
        Thread.currentThread().interrupt();
        terminated = false;
      }
    }
    assertTrue(terminated, "SDK completion executor did not terminate");
    return value;
  }

  @Test
  void persistEventReturnsBeforeSdkAndCompletesOnSdkThread() throws Exception {
    PendingSdk s = new PendingSdk();
    assertNull(
        assertReturnsBeforeSdkAndContinuesOnSdkThread(
            () -> s.store.persistEvent(DynamoDbEventWriteTest.event(1, 1)),
            s.write,
            TransactWriteItemsResponse.builder().build()));
  }

  @Test
  void persistEventAndSnapshotReturnsBeforeSdkAndCompletesOnSdkThread() throws Exception {
    PendingSdk s = new PendingSdk();
    assertNull(
        assertReturnsBeforeSdkAndContinuesOnSdkThread(
            () ->
                s.store.persistEventAndSnapshot(
                    DynamoDbEventWriteTest.event(1, 1), DynamoDbEventWriteTest.snapshot(1)),
            s.write,
            TransactWriteItemsResponse.builder().build()));
  }

  @Test
  void getEventsByIdSinceSeqNrReturnsBeforeSdkAndCompletesOnSdkThread() throws Exception {
    PendingSdk s = new PendingSdk();
    assertEquals(
        List.of(),
        assertReturnsBeforeSdkAndContinuesOnSdkThread(
            () -> s.store.getEventsByIdSinceSeqNr(AID, 0),
            s.query,
            QueryResponse.builder().build()));
  }

  @Test
  void getLatestSnapshotByIdReturnsBeforeSdkAndCompletesOnSdkThread() throws Exception {
    PendingSdk s = new PendingSdk();
    assertEquals(
        Optional.empty(),
        assertReturnsBeforeSdkAndContinuesOnSdkThread(
            () -> s.store.getLatestSnapshotById(AID),
            s.snapshotRead,
            BatchGetItemResponse.builder().build()));
  }
}
