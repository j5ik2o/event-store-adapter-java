package com.github.j5ik2o.event.store.adapter.java.spanner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.j5ik2o.event.store.adapter.java.core.AggregateId;
import com.github.j5ik2o.event.store.adapter.java.core.ContractViolationException;
import com.github.j5ik2o.event.store.adapter.java.core.EventEnvelope;
import com.github.j5ik2o.event.store.adapter.java.core.EventStore;
import com.github.j5ik2o.event.store.adapter.java.core.EventStoreConfig;
import com.github.j5ik2o.event.store.adapter.java.core.JsonPayloadSerializer;
import com.github.j5ik2o.event.store.adapter.java.core.OptimisticLockException;
import com.github.j5ik2o.event.store.adapter.java.core.RetentionFailure;
import com.github.j5ik2o.event.store.adapter.java.core.StorageException;
import com.google.api.gax.grpc.GrpcTransportChannel;
import com.google.api.gax.rpc.FixedTransportChannelProvider;
import com.google.cloud.NoCredentials;
import com.google.cloud.spanner.AbortedException;
import com.google.cloud.spanner.DatabaseClient;
import com.google.cloud.spanner.DatabaseId;
import com.google.cloud.spanner.ErrorCode;
import com.google.cloud.spanner.Options;
import com.google.cloud.spanner.ResultSet;
import com.google.cloud.spanner.Spanner;
import com.google.cloud.spanner.SpannerException;
import com.google.cloud.spanner.SpannerExceptionFactory;
import com.google.cloud.spanner.SpannerOptions;
import com.google.cloud.spanner.Statement;
import com.google.cloud.spanner.TransactionContext;
import com.google.cloud.spanner.TransactionManager;
import com.google.protobuf.ByteString;
import com.google.protobuf.Duration;
import com.google.protobuf.Empty;
import com.google.protobuf.Timestamp;
import com.google.protobuf.Value;
import com.google.rpc.RetryInfo;
import com.google.spanner.v1.BeginTransactionRequest;
import com.google.spanner.v1.CommitRequest;
import com.google.spanner.v1.CommitResponse;
import com.google.spanner.v1.CreateSessionRequest;
import com.google.spanner.v1.ExecuteSqlRequest;
import com.google.spanner.v1.PartialResultSet;
import com.google.spanner.v1.ResultSetMetadata;
import com.google.spanner.v1.ResultSetStats;
import com.google.spanner.v1.RollbackRequest;
import com.google.spanner.v1.Session;
import com.google.spanner.v1.SpannerGrpc;
import com.google.spanner.v1.StructType;
import com.google.spanner.v1.Transaction;
import com.google.spanner.v1.TransactionOptions;
import com.google.spanner.v1.Type;
import com.google.spanner.v1.TypeCode;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SpannerPreviousTransactionIdTest {
  private static final String PROJECT = "test-proj";
  private static final String INSTANCE = "test-inst";
  private static final String DATABASE = "test-db";
  private static final Metadata.Key<byte[]> RETRY_INFO_KEY =
      Metadata.Key.of("google.rpc.retryinfo-bin", Metadata.BINARY_BYTE_MARSHALLER);
  private static final AggregateId AGGREGATE_ID = AggregateId.of("Order", "819");

  private final List<AutoCloseable> resources = new ArrayList<>();

  @AfterEach
  void tearDown() throws Exception {
    for (int i = resources.size() - 1; i >= 0; i--) {
      resources.get(i).close();
    }
    resources.clear();
  }

  private static io.grpc.StatusRuntimeException abortedWithMinimalDelay(String msg) {
    Metadata metadata = new Metadata();
    RetryInfo info =
        RetryInfo.newBuilder()
            .setRetryDelay(Duration.newBuilder().setSeconds(0).setNanos(1_000_000))
            .build();
    metadata.put(RETRY_INFO_KEY, info.toByteArray());
    return Status.ABORTED.withDescription(msg).asRuntimeException(metadata);
  }

  private static SpannerException nonAbortedSubclassWithAbortedCode() throws Exception {
    Class<?> guard =
        Class.forName("com.google.cloud.spanner.SpannerException$DoNotConstructDirectly");
    Constructor<SpannerException> ctor =
        SpannerException.class.getDeclaredConstructor(
            guard, ErrorCode.class, boolean.class, String.class, Throwable.class);
    ctor.setAccessible(true);
    SpannerException ex =
        ctor.newInstance(
            guard.getEnumConstants()[0], ErrorCode.ABORTED, true, "non-subclass abort", null);
    assertEquals(ErrorCode.ABORTED, ex.getErrorCode());
    assertFalse(ex instanceof AbortedException);
    return ex;
  }

  private static final class WireRecord {
    final String rpc;
    final String session;
    final String sql;
    final String txId;
    final String prevTxId;

    WireRecord(String rpc, String session, String sql, String txId, String prevTxId) {
      this.rpc = rpc;
      this.session = session;
      this.sql = sql;
      this.txId = txId;
      this.prevTxId = prevTxId;
    }
  }

  private static final class FakeSpannerService extends SpannerGrpc.SpannerImplBase {
    final AtomicInteger sessionSeq = new AtomicInteger();
    final AtomicInteger txSeq = new AtomicInteger();
    final List<CreateSessionRequest> createSessionRequests = new CopyOnWriteArrayList<>();
    final List<WireRecord> wireRecords = new CopyOnWriteArrayList<>();
    final List<ExecuteSqlRequest> executeSqlRequests = new CopyOnWriteArrayList<>();
    final List<CommitRequest> commitRequests = new CopyOnWriteArrayList<>();
    final List<RollbackRequest> rollbackRequests = new CopyOnWriteArrayList<>();

    volatile Function<ExecuteSqlRequest, Status> streamingSqlStatusFn = req -> Status.OK;
    volatile Function<ExecuteSqlRequest, List<Long>> streamingSqlRowsFn = req -> List.of();
    volatile Function<ExecuteSqlRequest, Status> dmlStatusFn = req -> Status.OK;
    volatile Function<CommitRequest, Status> commitStatusFn = req -> Status.OK;

    @Override
    public void createSession(
        CreateSessionRequest request, StreamObserver<Session> responseObserver) {
      createSessionRequests.add(request);
      int n = sessionSeq.incrementAndGet();
      Session session =
          Session.newBuilder()
              .setName(request.getDatabase() + "/sessions/mux-" + n)
              .setMultiplexed(request.getSession().getMultiplexed())
              .build();
      responseObserver.onNext(session);
      responseObserver.onCompleted();
    }

    @Override
    public void beginTransaction(
        BeginTransactionRequest request, StreamObserver<Transaction> responseObserver) {
      String prev =
          request
              .getOptions()
              .getReadWrite()
              .getMultiplexedSessionPreviousTransactionId()
              .toStringUtf8();
      wireRecords.add(new WireRecord("BeginTransaction", request.getSession(), "", "", prev));
      String txId = "tx-" + txSeq.incrementAndGet();
      responseObserver.onNext(
          Transaction.newBuilder().setId(ByteString.copyFromUtf8(txId)).build());
      responseObserver.onCompleted();
    }

    @Override
    public void executeStreamingSql(
        ExecuteSqlRequest request, StreamObserver<PartialResultSet> responseObserver) {
      executeSqlRequests.add(request);
      boolean hasBegin = request.getTransaction().hasBegin();
      String txId = request.getTransaction().getId().toStringUtf8();
      String prev =
          hasBegin
              ? request
                  .getTransaction()
                  .getBegin()
                  .getReadWrite()
                  .getMultiplexedSessionPreviousTransactionId()
                  .toStringUtf8()
              : "";
      wireRecords.add(
          new WireRecord(
              "ExecuteStreamingSql", request.getSession(), request.getSql(), txId, prev));

      Status status = streamingSqlStatusFn.apply(request);
      if (!status.isOk()) {
        responseObserver.onError(
            status.getCode() == Status.Code.ABORTED
                ? abortedWithMinimalDelay(status.getDescription())
                : status.asRuntimeException());
        return;
      }

      String assignedTxId = hasBegin ? "tx-" + txSeq.incrementAndGet() : txId;
      ResultSetMetadata.Builder meta =
          ResultSetMetadata.newBuilder()
              .setRowType(
                  StructType.newBuilder()
                      .addFields(
                          StructType.Field.newBuilder()
                              .setName("seq_nr")
                              .setType(Type.newBuilder().setCode(TypeCode.INT64))));
      if (hasBegin) {
        meta.setTransaction(Transaction.newBuilder().setId(ByteString.copyFromUtf8(assignedTxId)));
      }
      PartialResultSet.Builder prs = PartialResultSet.newBuilder().setMetadata(meta);
      for (Long row : streamingSqlRowsFn.apply(request)) {
        prs.addValues(Value.newBuilder().setStringValue(Long.toString(row)));
      }
      responseObserver.onNext(prs.build());
      responseObserver.onCompleted();
    }

    @Override
    public void executeSql(
        ExecuteSqlRequest request,
        StreamObserver<com.google.spanner.v1.ResultSet> responseObserver) {
      executeSqlRequests.add(request);
      boolean hasBegin = request.getTransaction().hasBegin();
      String txId = request.getTransaction().getId().toStringUtf8();
      String prev =
          hasBegin
              ? request
                  .getTransaction()
                  .getBegin()
                  .getReadWrite()
                  .getMultiplexedSessionPreviousTransactionId()
                  .toStringUtf8()
              : "";
      wireRecords.add(
          new WireRecord("ExecuteSql", request.getSession(), request.getSql(), txId, prev));

      Status status = dmlStatusFn.apply(request);
      if (!status.isOk()) {
        responseObserver.onError(
            status.getCode() == Status.Code.ABORTED
                ? abortedWithMinimalDelay(status.getDescription())
                : status.asRuntimeException());
        return;
      }
      String assignedTxId = hasBegin ? "tx-" + txSeq.incrementAndGet() : txId;
      ResultSetMetadata.Builder meta = ResultSetMetadata.newBuilder();
      if (hasBegin) {
        meta.setTransaction(Transaction.newBuilder().setId(ByteString.copyFromUtf8(assignedTxId)));
      }
      responseObserver.onNext(
          com.google.spanner.v1.ResultSet.newBuilder()
              .setMetadata(meta)
              .setStats(ResultSetStats.newBuilder().setRowCountExact(1))
              .build());
      responseObserver.onCompleted();
    }

    @Override
    public void commit(CommitRequest request, StreamObserver<CommitResponse> responseObserver) {
      commitRequests.add(request);
      wireRecords.add(
          new WireRecord(
              "Commit", request.getSession(), "", request.getTransactionId().toStringUtf8(), ""));
      Status status = commitStatusFn.apply(request);
      if (!status.isOk()) {
        responseObserver.onError(
            status.getCode() == Status.Code.ABORTED
                ? abortedWithMinimalDelay(status.getDescription())
                : status.asRuntimeException());
        return;
      }
      responseObserver.onNext(
          CommitResponse.newBuilder()
              .setCommitTimestamp(Timestamp.newBuilder().setSeconds(1_700_000_000L))
              .build());
      responseObserver.onCompleted();
    }

    @Override
    public void rollback(RollbackRequest request, StreamObserver<Empty> responseObserver) {
      rollbackRequests.add(request);
      wireRecords.add(
          new WireRecord(
              "Rollback", request.getSession(), "", request.getTransactionId().toStringUtf8(), ""));
      responseObserver.onNext(Empty.getDefaultInstance());
      responseObserver.onCompleted();
    }
  }

  private DatabaseClient connectToFake(FakeSpannerService service) throws Exception {
    String serverName = "inproc-spanner-prev-txid-" + UUID.randomUUID();
    Server server =
        InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(service)
            .build()
            .start();
    resources.add(() -> {
      server.shutdownNow();
      server.awaitTermination();
    });

    ManagedChannel channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
    resources.add(channel::shutdownNow);

    Spanner spanner =
        SpannerOptions.newBuilder()
            .setProjectId(PROJECT)
            .setCredentials(NoCredentials.getInstance())
            .setChannelProvider(
                FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel)))
            .setBuiltInMetricsEnabled(false)
            .build()
            .getService();
    resources.add(spanner::close);
    return spanner.getDatabaseClient(DatabaseId.of(PROJECT, INSTANCE, DATABASE));
  }

  private static SpannerStorage openStorage(
      DatabaseClient client,
      int retryLimit,
      SpannerRetentionPolicy retentionPolicy,
      SpannerStorageHooks hooks)
      throws Exception {
    Constructor<SpannerStorage> ctor =
        SpannerStorage.class.getDeclaredConstructor(
            DatabaseClient.class, SpannerStorageConfig.class, SpannerStorageHooks.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        client,
        SpannerStorageConfig.builder()
            .tablePrefix("test")
            .transactionRetryLimit(retryLimit)
            .retentionPolicy(retentionPolicy)
            .build(),
        hooks);
  }

  private static SpannerStorage openStorage(
      DatabaseClient client, int retryLimit, SpannerStorageHooks hooks) throws Exception {
    return openStorage(client, retryLimit, SpannerRetentionPolicy.none(), hooks);
  }

  private static EventStore<String, String> eventStore(SpannerStorage storage) {
    return SpannerEventStore.create(
        storage,
        EventStoreConfig.<String, String>builder()
            .payloadSerializer(JsonPayloadSerializer.of(String.class))
            .snapshotSerializer(JsonPayloadSerializer.of(String.class))
            .build());
  }

  private static EventEnvelope<String> envelope(long seqNr) {
    return EventEnvelope.<String>builder()
        .aggregateId(AGGREGATE_ID)
        .seqNr(seqNr)
        .occurredAt(Instant.ofEpochSecond(1_700_000_000L, 123_456_789))
        .manifest("order.created")
        .payload("payload-" + seqNr)
        .build();
  }

  private static List<WireRecord> streamingSqlRecords(FakeSpannerService fake) {
    List<WireRecord> selects = new ArrayList<>();
    for (WireRecord record : fake.wireRecords) {
      if (record.rpc.equals("ExecuteStreamingSql")) {
        selects.add(record);
      }
    }
    return selects;
  }

  private static SpannerRetryWait recordingWait(
      AtomicBoolean closed, List<String> timeline, AtomicLong clock) {
    return new SpannerRetryWait(
        clock::get,
        ms -> {
          assertTrue(closed.get(), "ADR-0009: manager.close() must precede retry wait");
          timeline.add("wait");
          clock.addAndGet(ms * 1_000_000L);
        },
        () -> 0.0);
  }

  @Test
  void argumentAwareMockVerifiesBeginOverloadSelectionAndFallback() throws Exception {
    List<String> beginCalls = new ArrayList<>();
    List<AbortedException> passedAborts = new ArrayList<>();
    AtomicBoolean closed = new AtomicBoolean(true);
    List<String> timeline = new ArrayList<>();
    AtomicLong clock = new AtomicLong();

    DatabaseClient client =
        (DatabaseClient)
            Proxy.newProxyInstance(
                DatabaseClient.class.getClassLoader(),
                new Class<?>[] {DatabaseClient.class},
                (p, m, args) -> {
                  assertEquals("transactionManager", m.getName());
                  closed.set(false);
                  timeline.add("manager");
                  return Proxy.newProxyInstance(
                      TransactionManager.class.getClassLoader(),
                      new Class<?>[] {TransactionManager.class},
                      (mp, mm, ma) -> {
                        if (mm.getName().equals("begin")) {
                          if (mm.getParameterCount() == 0) {
                            beginCalls.add("begin()");
                            timeline.add("begin()");
                          } else if (mm.getParameterCount() == 1
                              && mm.getParameterTypes()[0] == AbortedException.class) {
                            AbortedException arg = (AbortedException) ma[0];
                            assertNotNull(arg);
                            beginCalls.add("begin(AbortedException)");
                            timeline.add("begin(AbortedException)");
                            passedAborts.add(arg);
                          } else {
                            throw new AssertionError("unexpected begin overload: " + mm);
                          }
                          return Proxy.newProxyInstance(
                              TransactionContext.class.getClassLoader(),
                              new Class<?>[] {TransactionContext.class},
                              (tp, tm, ta) -> {
                                throw new AssertionError(tm);
                              });
                        }
                        if (mm.getName().equals("commit")) {
                          timeline.add("commit");
                          return null;
                        }
                        if (mm.getName().equals("close")) {
                          closed.set(true);
                          timeline.add("close");
                          return null;
                        }
                        throw new AssertionError(mm);
                      });
                });

    AbortedException abort1 =
        (AbortedException)
            SpannerExceptionFactory.newSpannerException(ErrorCode.ABORTED, "first abort");
    SpannerException nonSubclassAbort = nonAbortedSubclassWithAbortedCode();
    AbortedException abort3 =
        (AbortedException)
            SpannerExceptionFactory.newSpannerException(ErrorCode.ABORTED, "third abort");

    AtomicInteger attempt = new AtomicInteger();
    SpannerStorage storage = openStorage(client, 5, SpannerStorageHooks.NONE);
    String result =
        SpannerTransactions.runReadWrite(
            storage,
            null,
            "append",
            tx -> {
              timeline.add("body");
              int n = attempt.incrementAndGet();
              if (n == 1) throw abort1;
              if (n == 2) throw nonSubclassAbort;
              if (n == 3) throw abort3;
              return "ok";
            },
            recordingWait(closed, timeline, clock));

    assertEquals("ok", result);
    assertEquals(
        List.of("begin()", "begin(AbortedException)", "begin()", "begin(AbortedException)"),
        beginCalls);
    assertEquals(2, passedAborts.size());
    assertSame(abort1, passedAborts.get(0));
    assertSame(abort3, passedAborts.get(1));
  }

  @Test
  void beforeCommitAbortedPropagatesSyntheticAndRealExceptionsWithinLimitAndAfterClose()
      throws Exception {
    // 1. Synthetic AbortedException (null ID) from beforeCommit -> normalized to empty on wire
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient realClient = connectToFake(fake);
      List<String> timeline = new ArrayList<>();
      AtomicBoolean closed = new AtomicBoolean(true);
      AtomicLong clock = new AtomicLong();
      DatabaseClient spyClient = spyManagerOrder(realClient, timeline, closed);

      AbortedException syntheticAbort =
          (AbortedException)
              SpannerExceptionFactory.newSpannerException(ErrorCode.ABORTED, "hook synthetic");
      AtomicInteger beforeCalls = new AtomicInteger();
      SpannerStorageHooks hooks =
          new SpannerStorageHooks() {
            @Override
            public void beforeCommit(AggregateId id) {
              timeline.add("beforeCommit");
              if (beforeCalls.incrementAndGet() == 1) {
                throw syntheticAbort;
              }
            }

            @Override
            public void afterCommit(AggregateId id) {
              assertTrue(closed.get());
              timeline.add("afterCommit");
            }
          };

      SpannerStorage storage = openStorage(spyClient, 1, hooks);
      String result =
          SpannerTransactions.runReadWrite(
              storage,
              AGGREGATE_ID,
              "append",
              tx -> {
                timeline.add("body");
                try (ResultSet rs = tx.executeQuery(Statement.of("SELECT 1"))) {
                  rs.next();
                }
                return "ok";
              },
              recordingWait(closed, timeline, clock));
      assertEquals("ok", result);
      assertEquals(
          List.of(
              "manager",
              "begin()",
              "body",
              "beforeCommit",
              "close",
              "wait",
              "manager",
              "begin(AbortedException)",
              "body",
              "beforeCommit",
              "commit",
              "close",
              "afterCommit"),
          timeline);
      List<WireRecord> selects = streamingSqlRecords(fake);
      assertEquals(2, selects.size());
      assertEquals("", selects.get(0).prevTxId);
      assertEquals("", selects.get(1).prevTxId);
    }

    // 2. Real AbortedException (known tx ID) from beforeCommit -> wire carries known ID, L+1 limit
    // holds
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      fake.commitStatusFn = req -> Status.ABORTED.withDescription("obtain real abort");
      AbortedException realAbort = null;
      try (TransactionManager m =
          client.transactionManager(
              Options.isolationLevel(TransactionOptions.IsolationLevel.SERIALIZABLE))) {
        TransactionContext tx = m.begin();
        try (ResultSet rs = tx.executeQuery(Statement.of("SELECT 1"))) {
          rs.next();
        }
        try {
          m.commit();
        } catch (AbortedException ex) {
          realAbort = ex;
        }
      }
      assertNotNull(realAbort);
      String knownTxId = fake.commitRequests.get(0).getTransactionId().toStringUtf8();
      assertFalse(knownTxId.isEmpty());

      fake.wireRecords.clear();
      fake.commitStatusFn = req -> Status.OK;
      AbortedException hookAbort = realAbort;
      AtomicInteger beforeCalls = new AtomicInteger();
      SpannerStorage storage =
          openStorage(
              client,
              1,
              new SpannerStorageHooks() {
                @Override
                public void beforeCommit(AggregateId id) {
                  beforeCalls.incrementAndGet();
                  throw hookAbort;
                }
              });
      StorageException exhausted =
          assertThrows(StorageException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertSame(hookAbort, exhausted.getCause());
      assertEquals(2, beforeCalls.get(), "L=1 allows 2 attempts total");
      List<WireRecord> selects = streamingSqlRecords(fake);
      assertEquals(2, selects.size());
      assertEquals("", selects.get(0).prevTxId);
      assertEquals(knownTxId, selects.get(1).prevTxId);
    }
  }

  @Test
  void sdkWireMatrixCoversCommitDmlReadFallbackSyntheticAndGetState() throws Exception {
    FakeSpannerService fake = new FakeSpannerService();
    DatabaseClient client = connectToFake(fake);

    // 1. Commit ABORTED -> inline read ABORTED (previous-ID fallback) -> success
    AtomicInteger step = new AtomicInteger();
    fake.commitStatusFn =
        req -> step.get() == 1 ? Status.ABORTED.withDescription("commit abort") : Status.OK;
    fake.streamingSqlStatusFn =
        req -> {
          int n = step.incrementAndGet();
          if (n == 2) {
            return Status.ABORTED.withDescription("mid-retry inline read abort");
          }
          return Status.OK;
        };

    SpannerStorage storage = openStorage(client, 5, SpannerStorageHooks.NONE);
    eventStore(storage).persistEvent(envelope(1));

    assertEquals(1, fake.createSessionRequests.size());
    assertTrue(fake.createSessionRequests.get(0).getSession().getMultiplexed());
    assertEquals(0, fake.rollbackRequests.size());

    List<WireRecord> selects = streamingSqlRecords(fake);
    assertEquals(3, selects.size());
    assertEquals("", selects.get(0).prevTxId);
    assertEquals("tx-1", selects.get(1).prevTxId);
    assertEquals(
        "tx-1",
        selects.get(2).prevTxId,
        "SDK onError fallback preserves tx-1 across mid-retry inline read ABORTED");

    // 2. DML ABORTED after head read propagates tx ID
    fake.wireRecords.clear();
    fake.streamingSqlStatusFn = req -> Status.OK;
    fake.commitStatusFn = req -> Status.OK;
    AtomicInteger dmlCalls = new AtomicInteger();
    fake.dmlStatusFn =
        req ->
            dmlCalls.incrementAndGet() == 1
                ? Status.ABORTED.withDescription("dml abort")
                : Status.OK;
    eventStore(storage).persistEvent(envelope(1));
    selects = streamingSqlRecords(fake);
    assertEquals(2, selects.size());
    assertEquals("", selects.get(0).prevTxId);
    assertFalse(selects.get(1).prevTxId.isEmpty());

    // 3. Initial inline read ABORTED leaves getState() == STARTED and sends empty prevTxId
    fake.wireRecords.clear();
    fake.dmlStatusFn = req -> Status.OK;
    fake.streamingSqlStatusFn = req -> Status.ABORTED.withDescription("initial read abort");
    AbortedException readAbort = null;
    try (TransactionManager m =
        client.transactionManager(
            Options.isolationLevel(TransactionOptions.IsolationLevel.SERIALIZABLE))) {
      TransactionContext tx = m.begin();
      try (ResultSet rs = tx.executeQuery(Statement.of("SELECT 1"))) {
        rs.next();
      } catch (AbortedException ex) {
        readAbort = ex;
        assertEquals(TransactionManager.TransactionState.STARTED, m.getState());
      }
    }
    assertNotNull(readAbort);
    fake.wireRecords.clear();
    fake.streamingSqlStatusFn = req -> Status.OK;
    try (TransactionManager m2 =
        client.transactionManager(
            Options.isolationLevel(TransactionOptions.IsolationLevel.SERIALIZABLE))) {
      TransactionContext tx = m2.begin(readAbort);
      try (ResultSet rs = tx.executeQuery(Statement.of("SELECT 1"))) {
        rs.next();
      }
      m2.commit();
    }
    assertEquals("", streamingSqlRecords(fake).get(0).prevTxId);
  }

  @Test
  void productEntrypointMatrixLimitsMidSuccessEnvelopeHeadHooksAndExecutionOrder()
      throws Exception {
    for (int limit : new int[] {0, 1, 5}) {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      fake.commitStatusFn = req -> Status.ABORTED.withDescription("always abort");

      AtomicInteger beforeCount = new AtomicInteger();
      AtomicInteger afterCount = new AtomicInteger();
      SpannerStorage storage =
          openStorage(
              client,
              limit,
              new SpannerStorageHooks() {
                @Override
                public void beforeCommit(AggregateId id) {
                  beforeCount.incrementAndGet();
                }

                @Override
                public void afterCommit(AggregateId id) {
                  afterCount.incrementAndGet();
                }
              });
      StorageException err =
          assertThrows(StorageException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertInstanceOf(AbortedException.class, err.getCause());
      assertEquals(limit + 1, beforeCount.get());
      assertEquals(0, afterCount.get());
      assertEquals(limit + 1, fake.commitRequests.size());

      List<WireRecord> selects = streamingSqlRecords(fake);
      assertEquals(limit + 1, selects.size());
      assertEquals("", selects.get(0).prevTxId);
      for (int i = 1; i <= limit; i++) {
        assertEquals("tx-" + i, selects.get(i).prevTxId);
      }

      List<ExecuteSqlRequest> journalInserts = new ArrayList<>();
      for (ExecuteSqlRequest req : fake.executeSqlRequests) {
        if (req.getSql().startsWith("INSERT INTO test_journal")) {
          journalInserts.add(req);
        }
      }
      assertEquals(limit + 1, journalInserts.size());
      for (ExecuteSqlRequest ins : journalInserts) {
        assertEquals("1", ins.getParams().getFieldsOrThrow("seq").getStringValue());
        assertEquals(
            "order.created", ins.getParams().getFieldsOrThrow("manifest").getStringValue());
      }
    }

    // Complete execution order on commit ABORTED -> retry -> commit success -> afterCommit
    FakeSpannerService fake = new FakeSpannerService();
    DatabaseClient realClient = connectToFake(fake);
    AtomicInteger commits = new AtomicInteger();
    fake.commitStatusFn =
        req ->
            commits.incrementAndGet() == 1
                ? Status.ABORTED.withDescription("first commit abort")
                : Status.OK;
    List<String> timeline = new ArrayList<>();
    AtomicBoolean closed = new AtomicBoolean(true);
    AtomicLong clock = new AtomicLong();
    DatabaseClient spyClient = spyManagerOrder(realClient, timeline, closed);
    SpannerStorage storage =
        openStorage(
            spyClient,
            5,
            new SpannerStorageHooks() {
              @Override
              public void beforeCommit(AggregateId id) {
                timeline.add("beforeCommit");
              }

              @Override
              public void afterCommit(AggregateId id) {
                assertTrue(closed.get());
                timeline.add("afterCommit");
              }
            });
    SpannerTransactions.runReadWrite(
        storage,
        AGGREGATE_ID,
        "append",
        tx -> {
          timeline.add("body");
          try (ResultSet rs = tx.executeQuery(Statement.of("SELECT 1"))) {
            rs.next();
          }
          return "ok";
        },
        recordingWait(closed, timeline, clock));
    assertEquals(
        List.of(
            "manager",
            "begin()",
            "body",
            "beforeCommit",
            "commit",
            "close",
            "wait",
            "manager",
            "begin(AbortedException)",
            "body",
            "beforeCommit",
            "commit",
            "close",
            "afterCommit"),
        timeline);
    List<WireRecord> selects = streamingSqlRecords(fake);
    assertEquals("", selects.get(0).prevTxId);
    assertEquals("tx-1", selects.get(1).prevTxId);
  }

  @Test
  void domainRejectionAfterCommitIsolationCloseFailureRetentionAndSessionNotFound()
      throws Exception {
    // 1. Domain rejection after abort (head advances -> OptimisticLockException)
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      AtomicInteger reads = new AtomicInteger();
      fake.streamingSqlRowsFn = req -> reads.incrementAndGet() == 1 ? List.of() : List.of(1L);
      fake.commitStatusFn = req -> Status.ABORTED.withDescription("abort before head advance");
      SpannerStorage storage = openStorage(client, 5, SpannerStorageHooks.NONE);
      assertThrows(
          OptimisticLockException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertEquals(2, reads.get());
      assertEquals(1, fake.commitRequests.size());
    }

    // 2. ContractViolationException (seq gap) does not retry
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      fake.streamingSqlRowsFn = req -> List.of(1L);
      SpannerStorage storage = openStorage(client, 5, SpannerStorageHooks.NONE);
      assertThrows(
          ContractViolationException.class, () -> eventStore(storage).persistEvent(envelope(3)));
      assertEquals(0, fake.commitRequests.size());
    }

    // 3. afterCommit failure isolation (even if afterCommit throws AbortedException)
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      SpannerException afterAbort =
          SpannerExceptionFactory.newSpannerException(ErrorCode.ABORTED, "afterCommit abort");
      SpannerStorage storage =
          openStorage(
              client,
              5,
              new SpannerStorageHooks() {
                @Override
                public void afterCommit(AggregateId id) {
                  throw afterAbort;
                }
              });
      StorageException err =
          assertThrows(StorageException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertSame(afterAbort, err.getCause());
      assertTrue(err.getMessage().contains("outcome is unknown"));
      assertEquals(1, fake.commitRequests.size());
    }

    // 4. close() failure on ABORTED preserves original AbortedException + suppressed close error
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient realClient = connectToFake(fake);
      fake.commitStatusFn = req -> Status.ABORTED.withDescription("commit abort with close fail");
      RuntimeException closeErr = new IllegalStateException("close failed");
      DatabaseClient spyClient =
          (DatabaseClient)
              Proxy.newProxyInstance(
                  DatabaseClient.class.getClassLoader(),
                  new Class<?>[] {DatabaseClient.class},
                  (p, m, a) -> {
                    if (m.getName().equals("transactionManager")) {
                      TransactionManager realMgr =
                          realClient.transactionManager((Options.TransactionOption[]) a[0]);
                      return Proxy.newProxyInstance(
                          TransactionManager.class.getClassLoader(),
                          new Class<?>[] {TransactionManager.class},
                          (mp, mm, ma) -> {
                            try {
                              Object res = mm.invoke(realMgr, ma);
                              if (mm.getName().equals("close")) {
                                throw closeErr;
                              }
                              return res;
                            } catch (InvocationTargetException ite) {
                              throw ite.getTargetException();
                            }
                          });
                    }
                    return m.invoke(realClient, a);
                  });
      SpannerStorage storage = openStorage(spyClient, 0, SpannerStorageHooks.NONE);
      StorageException err =
          assertThrows(StorageException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertInstanceOf(AbortedException.class, err.getCause());
      assertArrayEquals(new Throwable[] {closeErr}, err.getCause().getSuppressed());
    }

    // 5. SpannerRetention.retain (chunk path) retries ABORTED with previous_transaction_id
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      fake.streamingSqlRowsFn = req -> List.of(3L, 2L, 1L);
      AtomicInteger commits = new AtomicInteger();
      fake.commitStatusFn =
          req ->
              commits.incrementAndGet() == 1
                  ? Status.ABORTED.withDescription("retention commit abort")
                  : Status.OK;
      SpannerStorage storage =
          openStorage(client, 3, SpannerRetentionPolicy.delete(1), SpannerStorageHooks.NONE);
      Optional<RetentionFailure> failure = SpannerRetention.retain(storage, AGGREGATE_ID, 3L);
      assertTrue(failure.isEmpty());
      List<WireRecord> selects = streamingSqlRecords(fake);
      assertEquals(2, selects.size());
      assertEquals("", selects.get(0).prevTxId);
      assertEquals("tx-1", selects.get(1).prevTxId);
    }

    // 6. Session expiration (NOT_FOUND) does not retry and maps to StorageException
    {
      FakeSpannerService fake = new FakeSpannerService();
      DatabaseClient client = connectToFake(fake);
      fake.streamingSqlStatusFn = req -> Status.NOT_FOUND.withDescription("Session not found");
      SpannerStorage storage = openStorage(client, 5, SpannerStorageHooks.NONE);
      StorageException err =
          assertThrows(StorageException.class, () -> eventStore(storage).persistEvent(envelope(1)));
      assertInstanceOf(SpannerException.class, err.getCause());
      assertEquals(ErrorCode.NOT_FOUND, ((SpannerException) err.getCause()).getErrorCode());
      assertEquals(1, streamingSqlRecords(fake).size());
    }
  }

  private static DatabaseClient spyManagerOrder(
      DatabaseClient realClient, List<String> timeline, AtomicBoolean closed) {
    return (DatabaseClient)
        Proxy.newProxyInstance(
            DatabaseClient.class.getClassLoader(),
            new Class<?>[] {DatabaseClient.class},
            (p, m, a) -> {
              if (m.getName().equals("transactionManager")) {
                timeline.add("manager");
                closed.set(false);
                TransactionManager realMgr =
                    realClient.transactionManager((Options.TransactionOption[]) a[0]);
                return Proxy.newProxyInstance(
                    TransactionManager.class.getClassLoader(),
                    new Class<?>[] {TransactionManager.class},
                    (mp, mm, ma) -> {
                      if (mm.getName().equals("begin")) {
                        timeline.add(
                            mm.getParameterCount() == 1 ? "begin(AbortedException)" : "begin()");
                      } else if (mm.getName().equals("commit")) {
                        timeline.add("commit");
                      } else if (mm.getName().equals("close")) {
                        closed.set(true);
                        timeline.add("close");
                      }
                      try {
                        return mm.invoke(realMgr, ma);
                      } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                      }
                    });
              }
              return m.invoke(realClient, a);
            });
  }
}
