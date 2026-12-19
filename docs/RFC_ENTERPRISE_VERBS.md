# RFC: Enterprise Capability Verbs

- Status: Accepted
- Runtime floor: Java 8
- Compiler targets: Kobol 8, Kobol 17, and Kobol 21+

## Decision

Kobol adds narrow verbs over stable Java ports:

```kobol
WITH OPERATION "orders.accept" USING tracer:
  DISPLAY "accepted"
END-OPERATION

RECORD METRIC "orders.created" ADD 1
  USING meter DESCRIPTION "Orders created"

TRANSACTION USING data-runtime AS unit:
  CALL unit.commitBusinessWork
END-TRANSACTION

PUBLISH envelope USING publisher

AUTHENTICATE TOKEN token USING validator GIVING principal

GENERATE OPENAPI FROM metadata
  WITH catalog
  USING generator
  GIVING document

WITH RETRY "orders.publish" USING resilience:
  PUBLISH envelope USING publisher
END-RETRY

WITH TIMEOUT "orders.authorize" USING resilience POLICY timeout-policy:
  CALL payment.authorize
END-TIMEOUT
```

Generated code references narrow ports from `kobol-observe-core`,
`kobol-data-core`, `kobol-data-messaging`, `kobol-api-security`,
`kobol-api-openapi`, and `kobol-resilience-core`.

## Non-goals

1. Expose OpenTelemetry, JDBC, Hibernate, RabbitMQ, or Kafka types.
2. Create a runtime, thread, connection, exporter, or broker implicitly.
3. Add implicit retries, fallback policies, or hidden transaction state.
4. Capture caller locals across a transaction callback.
5. Recreate COBOL paragraph fall-through or ambient working storage.
6. Hide policy, runtime, credential, endpoint, or broker creation from Kobol.

## Observability

`WITH OPERATION` lowers to one `Tracer.startSpan(String)` call. The generated
block sets `OK` on normal completion. It sets `ERROR`, records the exception,
ends the span, and rethrows for `RuntimeException` or `Error`.
If telemetry cleanup also fails, the cleanup failure is attached with
`addSuppressed` to the original business failure.

The block cannot contain `RETURN`, `RAISE`, `RESPOND`, `STOP RUN`, or
`WAIT FOR EVENT`. This restriction
guarantees one deterministic span end without hidden control flow.

`RECORD METRIC` lowers to `Meter.counter(String, String).add(long)`.
It carries no label map, payload, or attribute value.

Diagnostics:

| Code | Condition |
|---|---|
| `E290` | Operation name is not `TEXT` |
| `E291` | Runtime is not `Tracer` |
| `E292` | Operation block contains an escaping control statement |
| `E293` | Metric name is not `TEXT` |
| `E294` | Metric description is not `TEXT` |
| `E295` | Metric increment is not `INTEGER` |
| `E296` | Metric runtime is not `Meter` |

## Transactions

`TRANSACTION` lowers to:

```java
runtime.execute(
    TransactionOptions.defaults(),
    unit -> {
        // transaction body
        return null;
    }
);
```

The runtime owns begin, commit, rollback, timeout, and resource acquisition.
The compiler does not create thread-local state.

The callback cannot contain `RETURN`, `RESPOND`, `STOP RUN`, or `WAIT FOR EVENT`.
It may capture caller-local values by immutable value. Synthetic methods receive
those values explicitly; they use no global or thread-local state. The body can
also read `DATA` and constants, declare transaction-local values, and use the
explicit unit alias.

Diagnostics:

| Code | Condition |
|---|---|
| `E300` | Runtime is not `TransactionRuntime` |
| `E301` | Body escapes with `RETURN`, `RESPOND`, `STOP RUN`, or `WAIT FOR EVENT` |
| `E302` | Retired; transaction callbacks now support immutable capture |

## Messaging

`PUBLISH` lowers to `MessagePublisher.publish(MessageEnvelope)`.
The call retains the adapter's typed failure and acceptance semantics.
It adds no retry, timeout, routing, idempotency, or outbox behavior.

Diagnostics:

| Code | Condition |
|---|---|
| `E310` | Message is not `MessageEnvelope` |
| `E311` | Runtime is not `MessagePublisher` |

`CONSUME` lowers to `MessageConsumer.start(MessageHandler)`. Normal completion
returns `Acknowledgement.ACK`. `RETRY MESSAGE` returns `RETRY`, and
`REJECT MESSAGE` returns `REJECT`.

RabbitMQ, Kafka, and Kafka 8 implement the shared lifecycle port. Existing
constructors remain source-compatible. Handler-bound consumers continue to call
their existing `start()` method.

Diagnostics:

| Code | Condition |
|---|---|
| `E320` | Runtime is not `MessageConsumer` |
| `E321` | Handler uses an escaping control statement |
| `E322` | Retry or reject statement appears outside `CONSUME` |
| `E323` | Retired; consumer callbacks now support immutable capture |

## API security and description

`AUTHENTICATE TOKEN` lowers to `TokenValidator.validate(String)` and stores the
typed `SecurityPrincipal`.

`GENERATE OPENAPI` lowers to
`OpenApiGenerator.generate(OpenApiMetadata, EndpointCatalog)`.

Diagnostics:

| Code | Condition |
|---|---|
| `E330` | Token is not `TEXT` |
| `E331` | Runtime is not `TokenValidator` |
| `E332` | Result target is not `SecurityPrincipal` |
| `E340` | Metadata is not `OpenApiMetadata` |
| `E341` | Catalog is not `EndpointCatalog` |
| `E342` | Generator is not `OpenApiGenerator` |
| `E343` | Result target is not `TEXT` |

## Resilience

`WITH RETRY` lowers to `Resilience.retry(String, RetryPolicy, ResilientCall)`.
`WITH TIMEOUT` lowers to
`Resilience.timeout(String, TimeoutPolicy, ResilientCall)`.

Omitting `POLICY` requests the corresponding `ofDefaults()` policy explicitly.
The compiler creates synthetic callback methods. Callback bodies cannot return or
escape their lexical block.

Diagnostics:

| Code | Condition |
|---|---|
| `E350` | Runtime is not `Resilience` |
| `E351` | Policy does not match the selected resilience operation |
| `E352` | Callback body contains an escaping control statement |

## Memory and concurrency

1. Operation blocks hold one span reference until deterministic closure.
2. Transaction work stores no caller stack or mutable callback closure.
3. Message envelopes remain immutable and adapter-independent.
4. Metrics allocate no label map or unbounded attribute collection.
5. Generated code starts no worker, broker thread, or telemetry exporter.
6. Adapter lifecycle stays outside generated source; `MessageConsumer.start`
   delegates thread and broker ownership to the adapter.

## Acceptance

1. Both compiler distributions parse and type-check every verb.
2. Bytecode executes on Java 8, 17, and 21 targets.
3. Spans end on normal and exceptional paths.
4. Transaction callbacks execute once and propagate rollback failures.
5. Published messages reach only `MessagePublisher`.
6. Consumer handlers return `ACK`, `RETRY`, or `REJECT` without a broker type.
7. Generated source compiles as Java.
8. No generated class names RabbitMQ, Kafka, OpenTelemetry, JDBC, or Hibernate types.
9. Java 21 Kobol sources authenticate, generate OpenAPI, retry, and time out.
10. Java 8 and 17 Kobol sources use retry and timeout without Java interop for
    the capability call itself.

## Boilerplate policy

Kobol does not use Lombok in public capability modules.

Lombok can shorten Java source, but its generated constructors, accessors,
builders, equals, and hash code exist only in compiled output. That weakens
Java 8 API inspection, Javadoc, annotation-processor reproducibility, and
native-image diagnosis. Public contracts must remain explicit and readable.

Kobol provides the equivalent language abstraction instead. A `RECORD` declares
fields once; the compiler emits Java bytecode and Java source. Record literals
use named fields, and generated records already provide display text, deep-copy
behavior, and interop methods. Future record value features need language tests
and must not expose annotation-processor behavior.
