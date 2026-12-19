# Corpus service

Corpus service builds the pseudonymous Náhuatl corpus in MongoDB. It consumes
`recording.contributions`, `review.verdicts`, `identity.users`, and `audio.cleaned` in
group `corpus`.
Kafka offsets are committed only after MongoDB commits both the projection and the
event ID. A failed record pauses its partition for a retry while other partitions
can continue.

A submitted contribution is admitted after a `COMPLETE` or `PARTIAL` closure
with at least one correct take. Working state stores recording metadata, takes,
verdicts, and the closure independently. Every relevant event reevaluates admission,
so the same correct takes appear when a closure reaches the consumer before the
recording events. A later closure can update or retract the entry. A deletion
retracts it and clears prior recording state.

The private `speaker_ids` collection maps identity IDs to random UUIDs. Only the
UUID appears in the corpus and its API. Source names, email addresses, notes and
reviewer identities are discarded. Speaker `sex` and `ageGroup` are null because
identity-service does not collect them yet. Takes reference content-addressed WAV
objects under `s3://recordings/original/`. Audio stays in object storage.

Each take also has `cleaned`, the noise-reduced copy made by audio-cleaning-service
(`TakeCleaned` on `audio.cleaned`), or null until it exists. It holds `uri`
(`s3://cleaned/<method>/…`), `sha256`, `method`, `methodVersion`, `snrBeforeDb`
and `snrAfterDb`. Copies are kept by the original's SHA-256, so they join their take
whichever event arrives first. A newer method version replaces an older copy, and a
deletion drops them. The original stays the reference audio.

## API

Use `Accept: application/vnd.api+json` and an identity-service bearer token.

| Request | Roles | Behavior |
| --- | --- | --- |
| `GET /api/v1/corpus/entries` | Specialist, admin | Filter by `filter[variant]`, `filter[category]`, `filter[kind]` or `filter[release]`. |
| `GET /api/v1/corpus/stats` | Specialist, admin | Counts by variant, category, kind, sex and age group, with entry, take and speaker totals. |
| `POST /api/v1/corpus/releases` | Admin | Freeze matching entry IDs. A duplicate ID returns 409. |
| `GET /api/v1/corpus/releases/{id}` | Specialist, admin | Read a frozen release and its entry IDs. |

Pass both `page[number]` and `page[size]` for entries. Pages start at 1, sizes
range from 1 to 100, and `meta.page` contains `number`, `size`, `total` and
`totalPages`. Omitting both parameters returns up to 500 entries. Entries are
ordered by contribution ID.

Create a release with JSON:API `Content-Type` and a document such as

```json
{"data":{"type":"releases","id":"2026.12","attributes":{"filter":{"kind":"WORD"}}}}
```

The optional ID defaults to the current UTC month (`YYYY.MM`). Omitting the
filter selects all current entries. Release membership is frozen in MongoDB.
Later retractions remove live entries, while the release's recorded IDs stay
fixed. Export and manifest publication are handled separately.

## Configuration and checks

Set `CORPUS_MONGODB_URI` to the authenticated MongoDB replica-set URI.
Kafka uses `CORPUS_KAFKA_BOOTSTRAP`, `CORPUS_KAFKA_USERNAME`,
`CORPUS_KAFKA_PASSWORD`, and `CORPUS_KAFKA_CA_PATH` for SASL_SSL
SCRAM-SHA-512 with PEM trust. Set `IDENTITY_JWKS_URI` to override
the default in-cluster signing-key URL.

Run `./gradlew test` with Docker available for MongoDB and Kafka Testcontainers.
Run `./gradlew bootJar` to produce `build/libs/corpus-service.jar`. See the
infrastructure README for deployment order and checks.

A new consumer group reads from the earliest retained offsets. Historical
reviews without verdict and closure events require a separate backfill before
they can appear in the corpus.

## Structured logs

Console logs use ECS JSON. Set `LOG_ENVIRONMENT` to the deployment environment
and use `LOG_FORMAT=` (an empty value) for plain text locally. Requests echo a
validated or generated `X-Request-Id`. Search for the same value in the
`request.id` log field. Request-completion messages include only the response
status; API error identifiers and documents retain their existing format.

When phase 3 event producers and consumers are wired for correlation, the
producer will carry the originating ID in the Kafka record header
`request-id`. The consumer will validate it, set `request.id` while processing
and clear it afterward. This phase changes HTTP correlation only.
