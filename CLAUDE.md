# CLAUDE.md

This file provides guidance to [Claude Code](https://claude.ai/code) when working with code in this repository.

Companion project: [`dropnext-monolith`](../dropnext-monolith), a sibling checkout. Conventions here are
intentionally kept uniform with that repo where it makes sense. What spans the two repos — the DSS ↔ monolith
contract, deploying, the sibling layout — is described in the workspace-level [`../CLAUDE.md`](../CLAUDE.md).

This file holds what applies to every change. Each subsystem is described in a file of its own under
`.claude/rules/`, which loads when you work on the files it covers (see "Where the subsystems are described").
Name constants rather than repeat their values in prose: the code is the source of truth for a number.


# Development commands

```bash
# Full build with tests
./gradlew build

# Build without tests
./gradlew build -x test

# Run application (human-only, see "Operational boundary")
./gradlew run

# Run tests only (add `-Ptest.htmlReport` for the HTML report; the XML the IDEs read is always written)
./gradlew test

# Clean build (removes all build artifacts)
./gradlew clean

# Coverage report (opt-in: without `-Pcoverage` the JaCoCo agent stays detached), lands in `build/reports/jacoco/test/`
./gradlew jacocoTestReport -Pcoverage

# Re-download the Shopify Admin Graphql schema (after bumping the API version, see `.claude/rules/graphql.md`).
# The only task that reaches out to Shopify: a normal build compiles against the committed schema.
./gradlew graphqlIntrospectSchema

# Re-generate the typed Kotlin Graphql client from the `.graphql` files in `src/resources/`
./gradlew graphqlGenerateClient

# Re-generate the monolith DTOs and `OutBoundMonolithPaths` from `src/resources/monolith-dss-openapi.json`
# (both also run automatically as a dependency of `compileKotlin`)
./gradlew openApiGenerate generateOutBoundMonolithPaths

# Compare that copy with the document the sibling `../dropnext-monolith` last rendered (`./gradlew renderDssOpenApi`
# there); fails only on a breaking difference, skips with a reason when the sibling or its document is absent.
# Part of `check`, so it runs on every `build`. Reads two files: never builds the monolith, never reaches the network.
./gradlew checkMonolithContractCopy
```


# IntelliJ `MCP Server` integration

Assume we run IntelliJ with `MCP Server` enabled and the following Run Configurations (checked in):

* `.idea/runConfigurations/dss__BUILD_.xml` (`dss [BUILD]`) — runs the Gradle `build` task
* `.idea/runConfigurations/dss__TEST_.xml` (`dss [TEST]`) — runs the Gradle `test` task

Use this MCP to run the tests; you can also run them from `bash`, but that is usually slower. You choose.
There is no `[APP]` configuration: running the service needs a public HTTPS origin (a tunnel) and real Shopify
credentials, so the human developer starts it — see "Operational boundary".


# Operational boundary
A developer machine's `.env` can hold real Shopify app credentials and a staging or production
`MONOLITH_BASE_URL`, which hands out real shops' Admin tokens. Anything that would act on a real shop or a remote monolith is **human-only**; Claude (and any
other automation) must not:

* start the service (`./gradlew run`, the container) or send requests to a running instance,
* trigger the OAuth install (`/install`) or the embedded page's token exchange (`POST /app/install`), both of which
  register webhooks on the shop,
* call `PUT /stores/api-key`, `POST /sync-shipments-with-fulfillments` or `POST /tracking-update` on a real shop,
* use `curl` (or any client) against a Shopify Admin API or a remote monolith with a real token.

This rule is categorical — it is not overridable per-turn. If the user asks for such a command to be run, print the
exact command for the human developer to execute manually, but **never** run it. The test suite is always safe: it
talks only to in-process fakes. `graphqlIntrospectSchema` is safe too: it reads Shopify's public schema proxy without
a token.


# Architecture overview

## Technology stack
- **Language**: Kotlin on JVM 25 (the Gradle toolchain downloads it).
- **Web framework**: [Ktor](https://ktor.io/) server on the CIO engine; `dssModule.kt` installs the plugins (from `lib/ktor/`) and the routes.
- **HTTP client**: Ktor client on OkHttp. One shared client (`createSharedHttpClient()` in
  `lib/ktor/httpClientBuilders.kt`) plus a derived monolith client with retries; `ArchitectureTest` forbids
  constructing an `HttpClient(...)` anywhere else.
- **Graphql client**: [graphql-kotlin](https://github.com/ExpediaGroup/graphql-kotlin), typed at compile time against
  the Shopify Admin schema (see `.claude/rules/graphql.md`).
- **Monolith contract**: OpenAPI. The DTOs (`dropnext.dss.contract`) and `OutBoundMonolithPaths` are generated from
  the checked-in copy of the monolith's document, `src/resources/monolith-dss-openapi.json`.
- **Serialization**: `kotlinx.serialization` through three shared configs in `lib/json/`: `AppJson` (inbound),
  `MonolithJson` (what this service sends the monolith as a client) and `ContractJson` (what it answers a monolith call
  with, through `respondContract`); `ArchitectureTest` forbids an ad-hoc `Json {}` elsewhere.
- **Results**: [result4k](https://github.com/fork-handles/forkhandles/tree/trunk/result4k) `Result<T, E>`: every
  outbound call answers `ShopifyResult<T>` or `MonolithResult<T>`; see "Error handling".
- **Logging**: kotlin-logging over Logback, with a per-request `trace_id` in the MDC; message detail keys are camelCase
  (`productRef=`, `tookMs=`), MDC keys snake_case (`trace_id`, `shopify_webhook_ref`); see `.claude/rules/logging.md`.
- **Testing**: JUnit 5 with Kotlin power-assert, Konsist for architecture tests, hand-written fakes (no mocking library).

## Project structure
```
/src/dropnext/dss                # Application code (Kotlin)
├── app.kt                       # `main`: reads `Config` (env + `.env`), builds the dependency graph, starts the server with `dssModule`
├── dssModule.kt                 # `Application.dssModule(deps, warmUp)`: the one composition root — plugins, the warm-up trigger and every route family
├── dependencies.kt              # `DssDependencies` + `dssDependencies(config, …)`: the whole object graph, built once; tests override collaborators
├── boot/                        # What the process starts with and does before taking traffic: `config/` (`Config.from(env)`, the `.env` reader, the `DROPNEXT_SECRETS_JSON` expansion) and `warmup/` (the warm-up, `Readiness`)
├── domain/                      # The vocabulary every layer shares, depending on nothing of ours: `ShopDomain`, ids and secrets (value classes), access scopes, the install reports
│   └── fulfillment/             # Pure logic over an order snapshot: the open-line index, the fulfillment-order matcher, a package's content and the cancel plan, request validation
├── handler/                     # Ktor handlers, one `*Handlers` class per route family: resolve the shop, call a workflow, map its answer (`toDssError`) onto the response
├── routing/                     # One `Route.*Routes(handlers)` per handler family; nothing but path ↔ handler bindings
├── path/                        # `Paths`: every inbound path constant
├── mapper/                      # Shopify snapshot or domain report → monolith contract DTO
├── presentation/                # Pure view layer: a report in, HTML string out; no Ktor or Shopify-schema types
├── workflow/                    # Orchestrations composing service primitives; no Ktor server types
└── lib/                         # Stand-alone building blocks; may depend on `domain` and `contract`, never on an application package nor on each other
    ├── shopify/                 # Shopify primitives: GIDs, `oauth/`, `webhook/` (HMAC, topics, parsers), `graphql/` (`ShopifyGraphqlService` + factory), `token/` (`ShopTokenStore`)
    ├── monolith/                # `MonolithService` + `HttpMonolithService`, error-body parsing, failure logging; `drift/` is the build's contract-copy comparison
    ├── json/                    # `AppJson`, `MonolithJson` and `ContractJson`
    ├── crypto/                  # The one HMAC-SHA256 and constant-time compare
    ├── slf4j/                   # The MDC keys (`trace_id` is the one the monolith shares), `currentTraceId()`, `withMdcEntries`
    ├── logflare/                # `LogflareAppender` and `LogflareBatchSender`
    └── ktor/                    # One `install*` function per plugin, `DssError` + `respondError`, `respondContract`, HTTP client builders

/src/resources                   # `logback.xml`, the `.graphql` operations, `monolith-dss-openapi.json`
/src/graphql-schema              # Introspected Shopify Admin schema (committed; regenerated by `graphqlIntrospectSchema`)
/build/generated                 # Never edit: the Graphql client, the contract DTOs and `OutBoundMonolithPaths`
/test/dropnext/dss               # Mirrors `src/`, plus `testutil/{fake,fixture,helper}/` for everything that is not a test
/docs                            # Project documentation
/specs                           # Specs produced by AI agents developing non-trivial changes
```

The service is stateless: no database, no migrations. Per-shop Shopify Admin tokens live in the in-memory
`ShopTokenStore`, filled by the install (the OAuth callback or the token exchange) or by the monolith through
`PUT /stores/api-key`, with a lookup on the
monolith (`GET /stores`) on a miss. `Config.from(env)` in `boot/config/Config.kt` is the one place that reads the
environment (the variables are listed in `README.md`); a variable not read there is not a variable.

## Fulfillment orders
DropNext does not model Shopify's fulfillment orders. It supplies every order line whose variant, shipping region and
currency match an active quotation for the retailer, wherever Shopify routes that line. Fulfillment orders exist in
this service only because Shopify's fulfillment API is built on them: the shipment sync reads them live from Shopify
when it creates fulfillments, and matches by variant because the monolith names shipment lines by
`shopify_variant_ref`, not by Shopify line id. Nothing on the order-ingest side needs to know which fulfillment order
holds a line; do not add precision there.

## Where the subsystems are described
Each of these loads by itself when you work on the files it covers. Read the one for the area you change.

| File | Covers |
|---|---|
| `.claude/rules/webhooks.md` | The inbound Shopify webhook flow: verification, dispatch, budgets, the status Shopify gets, the delivery report; reporting access problems to the monolith. |
| `.claude/rules/monolith-api.md` | The routes the monolith calls (auth, statuses, throttling, the store status and re-registration), the outbound monolith client (timeouts, retries, errors), the contract DTO conventions. |
| `.claude/rules/oauth-install.md` | The OAuth install, the install page, and what custom distribution means for the app. |
| `.claude/rules/runtime.md` | The dependency wiring, the lifecycle, the warm-up and readiness gate. |
| `.claude/rules/graphql.md` | The Shopify Graphql operations: files, codegen, the API version bump, triage, query cost. |
| `.claude/rules/error-handling.md` | `ShopifyError`, `MonolithError` and `DssError` in full. |
| `.claude/rules/logging.md` | Logflare, the trace id and the MDC, the logging conventions. |
| `.claude/rules/tests.md` | The test flavors, the fakes and helpers, the suite's own rules. |
| `.claude/rules/workflow.md` | The four-phase spec workflow for non-trivial changes. |
| `docs/FULFILLMENT_VERIFICATION.md` | How the shipment ↔ fulfillment sync was verified, and its known limits. |
| `docs/PUBLIC_APP_VERIFICATION.md` | What to check by hand before retailers install the public app, and the questions only a real shop answers. |


# Internal dependency policy
`test/dropnext/dss/ArchitectureTest.kt` is the formal specification, in Konsist, of what a package may import:
`domain` depends on nothing of ours, `boot` is imported only by `handler` and the root package and depends on no
application package, `lib` never on an application package and its sub-packages never on each other (only on
`lib/json`, `lib/crypto`, `lib/slf4j`), `workflow` never on the HTTP or view layers, `presentation` on nothing but
`domain`. It keeps the house rules too: no reflection, no wildcard imports, snake_case JSON keys, no ad-hoc `Json {}`
or `HttpClient(...)`, only `boot/config` reads the environment, only `startWarmUp` marks the service ready, only
`lib/slf4j` touches the MDC, secrets redact and never serialize, Graphql-generated types only where allowed, no
hand-written contract DTOs, and the file naming rule. `TestSuiteArchitectureTest` does the same for `test/`.
Add a rule before introducing a new layer, and extend an allowlist only with a one-line comment saying why; an entry
that no longer matches anything fails the build.


# External dependency policy
We prefer not to add any library dependencies to the project.
If it is important that a dependency is added, that should be mentioned as soon as possible (during planning or speccing).
A human always has to accept that a dependency is added.
Browse the internet to ensure you suggest the latest stable version of the dependency (unless you have a good reason not to: state that reason clearly).
When suggesting Java or Kotlin libraries, investigate if they --or their transitive dependencies-- make use of JVM reflection: state your findings.


# Reflection policy
We do not use reflection in our own code, and the `ArchitectureTest` guards it.
There are no exceptions at present; an unavoidable one is exempted in the `ArchitectureTest`, with its reason.
The rule covers our code, not every library: graphql-kotlin brings `kotlin-reflect` onto the runtime classpath.
That is one more reason a new dependency's use of reflection is investigated before it is added.


# Error handling
- **Expected failures are values, not exceptions.** Every outbound call answers a result4k `Result` (`ShopifyResult<T>`
  or `MonolithResult<T>`) whose sealed error knows whether a retry can help. The triage happens once, inside the
  `Http…Service`; a caller pattern-matches on `Success` / `Failure`. Exceptions are for bugs.
- **Handlers answer through `DssError`** (`lib/ktor/DssError.kt`): no scattered `call.respond(HttpStatusCode.…)`.
- **Request-shape failures are the framework's**: a handler calls `call.receive<T>()` and only ever sees a valid request.
- **Generic error messages in production**: never leak internal state or an upstream response body to the caller;
  the details go to the log, under the request's `trace_id`.

The full taxonomy is in `.claude/rules/error-handling.md`.


# Security
- **Inbound Shopify webhooks** are authenticated by the `X-Shopify-Hmac-Sha256` body signature
  (`ShopifyHmacVerifierService.verifyWebhook`, constant-time compare); the OAuth callback by its query-string HMAC
  plus our signed `state`. The signature covers the body only, not the headers. The embedded page's query is signed as
  the callback's is; `POST /app/install` by the ID token App Bridge issued (`verifyShopifyIdToken`: HS256 with the
  client secret, the client id as audience, a minute's lifetime), which alone names the shop whose token is exchanged.
- **Inbound monolith calls** are authenticated by `Authorization: Bearer <MONOLITH_TO_DSS_API_KEY>`, compared in constant time
  by the `bearer` provider behind `authenticate(MONOLITH_WEBHOOK_AUTH)` — a new monolith-facing route goes inside
  that block.
- **Outbound to the monolith** is HTTPS-only in production (`DSS_ALLOW_INSECURE_MONOLITH` is the dev escape hatch);
  `DSS_TO_MONOLITH_API_KEY` travels in the `Authorization` header, never in a URL.
- **Nothing secret in the logs**: no Admin tokens (`shpat_…`), no `Authorization` headers, no request or response
  bodies. The HTTP clients deliberately do not install Ktor's `Logging` plugin — keep it that way. Log the path, never
  the URI, because the OAuth callback carries `code` and `hmac` in the query string.
- **Request bodies are capped** (`MAX_REQUEST_BODY_BYTES`), because the webhook body is read before its HMAC is checked.


# Testing
All tests are in-process and fast; pick the cheapest flavor that exercises the behavior (pure unit → fake-backed →
wire-level).

- **Fakes, never mocks**: a fake is a hand-written implementation of our own interface that records what it was asked.
- **Assert both** the HTTP status and the effect in request → response tests; a status alone proves little.
- **Never broaden an `assert` to make a test pass.** A well-designed failing test beats a weak passing one — leave it
  failing and tell me. Allowing more than one HTTP status in one assert is the tell-tale sign.
- Kotlin power-assert, one fact per `assert`; fixtures have names (`minimalOrder()`, `testConfig()`, …).
- Every method of an outbound interface needs a wire-level test whose response carries data.
- A request → response test goes through `withDssApp(deps)`.

The mechanics are in `.claude/rules/tests.md`.


# Code style
- **2 spaces indentation** (defined in `.editorconfig`)
- **Use `val` over `var`** wherever possible
- **Expression bodies** for short (one or two lines long) single-expression functions
- **Kotlin-style** over Java-style code
- **No `lateinit`** in production code; favor immutable `val` modeling
- **Generic error messages in production** never leak internal state to users (in development be more verbose)
- **2 returns between the import block and the first statement**
- **Prefer the kotlinesque `headerNames.forEach { headerName -> ... }` over `for (headerName in headerNames) { ... }`**
- Dedupe code where reasonable, or propose areas for deduplication when providing a summary of the changes made
- **Extract common variables early** and **return early** when possible
- Instead of fully qualified type references (e.g. `dropnext.dss.lib.shopify.ShopDomain`), use proper imports and the
  short form (e.g. `ShopDomain`) unless ambiguity needs to be avoided.


# Naming
General rules, everywhere:
- Pay attention to naming: a function returning a collection should have a plural name, a function returning a single
  item should have a singular name, etc.
- Prefer improving a name (to make it self-documenting) over adding a doc comment.
- **An `Id` is DropNext's, a `Ref` another system's**: the monolith's ids (`StoreId`, `store_id`, `trace_id`) are
  `Id`/`_id`, Shopify's are `Ref`/`_ref` (`ShopifyOrderRef`, `shopify_variant_ref`), in types, names, contract keys
  and log keys alike. Shopify's own names stay Shopify's (its Graphql types and queries, webhook headers and payload
  keys, OAuth's `client_id`). `ArchitectureTest` checks the value classes and the contract copy's keys.
- **Graphql casing** in our own identifiers, log strings and documentation: `Graphql` (PascalCase, e.g.
  `GraphqlClientCache`), `Gql` (short PascalCase, e.g. `GqlClient`) or `gql` (camelCase / lowercase, e.g. `gqlClient`,
  `gql-schema`). **Never** `GraphQL` or `GraphQl`. Third-party types like
  `com.expediagroup.graphql.client.ktor.GraphQLKtorClient` keep their upstream casing in imports, but our variables
  and fields holding such instances follow the rule (e.g. `private val gqlClient: GraphQLKtorClient`).

Files and types:
- A file whose main declaration is a class or interface is `PascalCase.kt` after it (`ShopDomain.kt`); a file of
  top-level functions is `lowerCamel.kt` after its main function (`syncShopifyTrackingEvent.kt`,
  `oauthRoutes.kt`). The `test/` → `src/` mirroring check in `TestSuiteArchitectureTest` relies on this.
- **Handlers**: one `<Family>Handlers` class per route family in `handler/<Family>Handlers.kt`, with `handle<What>`
  methods (`handleShopifyWebhook`, `handleTrackingUpdate`).
- **Routing**: `routing/<family>Routes.kt` defines a single `Route.<family>Routes(handlers)`. Not `install…`: in
  Ktor that verb means installing a plugin, and `lib/ktor/install*.kt` is where those live.
- **Services**: `<Name>Service` is the interface, `Http<Name>Service` the real implementation and `Fake<Name>Service`
  (in `test/`) the fake; the same for `ShopifyGraphqlServiceFactory`. Adding an outside dependency means adding all three.
- **Outcome types**: one call answers a result4k `Result` (`ShopifyResult<T>`, `MonolithResult<T>`); a summary of
  many is a `*Report` (`WebhookRegistrationReport`, `ShopInstallReport`, `ShipmentSyncReport`); what a view renders is
  an `*Outcome` (`MonolithPersistOutcome`). Errors are the sealed `ShopifyError`, `MonolithError` and `OAuthError`,
  nothing else; a workflow that stops part-way may wrap its error with the report of what it did
  (`StoppedShipmentSync`).
- **Secrets and ids** are value classes in `domain/` (`ShopifyAdminToken`, `MonolithToDssApiKey`, `ShopifyOrderRef`, …); a
  `String` token or a `Long` id only exists on the contract DTOs and is wrapped at the handler boundary.
- **Paths**: inbound constants live in `Paths`; outbound path objects are `OutBound<Target>…Paths`.
- **Tests**: `<SourceFile>Test.kt` in the mirrored package (see `.claude/rules/tests.md`).


# Implementation workflow for small changes
Do the work and make sure the tests still pass. That's it.


# Implementation workflow for non-trivial changes
Any change touching **new handlers, new or modified Graphql operations, new outbound monolith calls, new webhook topic
handling, the OAuth/install flow, or anything security-relevant** follows our Verified Spec-Driven Development (VSDD)
loop; skip it for typo fixes, comment updates, doc tweaks, or single-line config changes.

- **Phase 1 — Spec crystallization.** Articulate what changes, the behavioral contract, edge cases, and the reuse
  inventory; deliver small, sequential spec files under `/specs/<end-goal>/NNN-title.md` (numbered in tens). Human
  approval is required before coding.
- **Phase 2 — Test-first (Red → Green → Refactor).** Re-read the (possibly edited) specs, write failing tests first,
  then the minimal implementation, then refactor while green. Compile `main` cleanly after each code-changing step.
  Do **not** reference spec numbers/names in `.kt`, `.graphql` or spec-JSON comments — specs are ephemeral.
- **Phase 3 — Verification checks.** Review spec fidelity, test quality, security surface, architecture-test
  compliance, naming, and traceability; record findings in a `VERIFICATION.md` in the spec folder.
- **Phase 4 — Implement the verification fixes.** Loop back per issue (spec gap → Phase 1, weak test → Phase 2 Red,
  implementation issue → Phase 2 Refactor). Never patch forward or weaken assertions.

The full four-phase procedure is in `.claude/rules/workflow.md`.


# Natural language instructions
Since code contains a lot of natural language text (mostly in comments, but also in the UI of the application), the project prefers:
* Full sentences: starting with a capital letter and ending with a dot (".")
* No capitalization of every major word in headings and titles (so "Code style" is preferred over "Code Style")
* Add particles (the, a, an, etc.) in sentences where they are supposed to be (IntelliJ's spell checker annoys me otherwise)
* American spelling everywhere English is used: identifiers, comments, docs, log messages and UI text (so "color", "initialize", "canceled" and "behavior" are preferred over "colour", "initialise", "cancelled" and "behaviour")


# Commenting
We appreciate terse comments that explain why the code they document was needed,
**especially** important when the "why" is not obvious to a human from just reading the code!

## Documentation comments (KDoc)
Should follow the same "why" + "terse" rules as other comments.
Doc comments that just restate the function name, return value, and parameters are utterly useless and forbidden!
Prefer to improve the name of the function or class (to make it self-documenting) over adding a doc comment.

If doc comments can fit on one line, they should be on one line! So:

    /** Short doc comment. */

Over:

    /**
     * Short doc comment
     */

In all cases: avoid comments that do not add value. For instance a function by the name `markFulfilled`
that consists of 3 simple statements should not have a KDoc comment saying "Marks as fulfilled" — that's just noise.

Generated code (everything under `build/generated/`) is never commented or edited: fix the `.graphql` file or the
OpenAPI spec instead.
