# Plan — FKPOC-1543

**Migrate rimfrost-framework-regel-maskinell to per-request handlaggningInstanceBaseUrl**

## Background

`rimfrost-framework-handlaggning-adapter` 2.0.0 removes the static `handlaggning.api.base-url`
config property. All adapter calls now require `baseUrl` as the first argument:
`readHandlaggning(String baseUrl, UUID id)` and `updateHandlaggning(String baseUrl, HandlaggningUpdate update)`.

The base URL is no longer static — it comes per-request from the Kafka message field
`handlaggningInstanceBaseUrl` (added in FKPOC-1511, available on `RegelDataRequest`).

The adapter is a transitive dependency through `rimfrost-framework-regel`. Upgrading that
dependency to the version released from FKPOC-1511 will bring in adapter 2.0.0.

`rimfrost-framework-regel` (base class `RegelRequestHandlerBase`) already exposes updated
protected methods with the new signatures:
- `getHandlaggning(String handlaggningInstanceBaseUrl, UUID handlaggningId, CloudEventData cloudEventData)`
- `updateHandlaggning(String handlaggningInstanceBaseUrl, HandlaggningUpdate handlaggningUpdate, CloudEventData cloudEventData, UUID uppgiftId)`

`RegelMaskinellRequestHandler` has private wrapper methods `getHandlaggning(UUID)` and
`updateHandlaggning(HandlaggningUpdate, UUID)` that adapt the adapter calls to the
`Result<T>` / `boolean` return types expected by `RetryUtil`, and handle maskinell-specific
conflict detection. These wrappers are retained but updated to accept `baseUrl` as the
first argument.

## Repos affected

- **rimfrost-framework-regel-maskinell** — all production and test changes

## Steps

- [x] **1. Uppdatera krav.md**

  Uppdatera `docs/krav.md` med krav på per-request bas-URL (FRALL-FR-07).
  Redan klart i denna branch.

- [x] **2. Uppgradera rimfrost-framework-regel-beroende**

  Uppdatera `pom.xml` från `rimfrost-framework-regel` `1.6.2` till den version som
  innehåller FKPOC-1511-ändringarna (adapter 2.0.0, asyncapi 1.3.1).

  Kör `mvn clean test-compile` för att verifiera att de förväntade felen uppstår på
  `readHandlaggning`/`updateHandlaggning`-call sites i `RegelMaskinellRequestHandler`.

- [x] **3. Uppdatera RegelMaskinellRequestHandler**

  Uppdatera de privata wrapper-metoderna till att ta emot `baseUrl` som första argument:
  - `getHandlaggning(UUID)` → `getHandlaggning(String baseUrl, UUID)`
  - `updateHandlaggning(HandlaggningUpdate, UUID)` → `updateHandlaggning(String baseUrl, HandlaggningUpdate, UUID)`

  Uppdatera call sites i `handleRegelRequest` att skicka med `request.handlaggningInstanceBaseUrl()`:
  - `RetryUtil.getWithRetries(() -> getHandlaggning(request.handlaggningId()), ...)` →
    `RetryUtil.getWithRetries(() -> getHandlaggning(request.handlaggningInstanceBaseUrl(), request.handlaggningId()), ...)`
  - `RetryUtil.runWithRetries(() -> updateHandlaggning(regelSuccessResult.handlaggningUpdate(), request.handlaggningId()), ...)` →
    `RetryUtil.runWithRetries(() -> updateHandlaggning(request.handlaggningInstanceBaseUrl(), regelSuccessResult.handlaggningUpdate(), request.handlaggningId()), ...)`

  Kör `mvn test-compile -q` för att verifiera att produktionskoden kompilerar utan fel.

- [x] **4. Uppdatera tester**

  Uppdatera Mockito-stubbar i de två testklasserna att använda de nya två-arg-signaturerna:
  `readHandlaggning(any(), any())` och `updateHandlaggning(any(), any())`.

  - `RegelMaskinellKafkaFaultHandlingTest` — 6 stubbar
  - `RegelMaskinellFaultHandlingTest` — 14 stubbar

  Lägg till `handlaggningInstanceBaseUrl` i `ImmutableRegelDataRequest`-builders i testdata
  om det saknas.

  Kör `mvn test` och verifiera att hela testsviten är grön.

## Out of scope

- Ändringar i andra regel-ramverksrepon (hanteras i FKPOC-1542, FKPOC-1544, FKPOC-1545)
- Arkitektonisk lösning för REST-lager (ej aktuellt i maskinell — Kafka-only)
