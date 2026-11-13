# 010 — Measure the requested cost of every operation

Status: draft, awaiting human approval.
Depends on: nothing.


## What changes

- **A human step first.** Find the requested cost of `GetOrderForDss` as Shopify reports it, by either:
  - the `Shopify query cost operation=GetOrderForDss requested=…` info line in the production or staging log
    (`ShopifyQueryCostReporter` samples it per shop and operation at most once a minute), or
  - one run of the query against a development store with the Graphiql app.

  Claude must not run it (`CLAUDE.md`, "Operational boundary"). Record the number in this spec's appendix.
  - Under 1,000: the estimate in `000` is wrong. Stop here, keep 010's check below, and drop 020 and 030 or rescope
    them as cost reductions.
  - `MAX_COST_EXCEEDED`, or over 1,000: carry on with 020 and 030.

- **A static cost check in the test suite.** A new test reads every `src/resources/*.graphql` operation and computes
  its requested cost by Shopify's documented rule (an object costs 1; a connection costs 2 plus `first` times its
  node's cost; a scalar or enum costs 0; a mutation costs 10). Page sizes come from the constants the service passes as
  variables, so the test must be told the value of each variable, which keeps the constants and the check in step.
  It fails when an operation's estimate is over `QUERY_COST_WARNING_THRESHOLD` (750).
- **A captured answer per order query.** The wire-level test of `orderForDss` gets a response fixture captured from a
  real answer, `extensions.cost` included, so the cost reporter is exercised with a real number.


## Behavioral contract

- The cost check has no network access and needs no token.
- Every operation in `src/resources/` is checked. A new operation is checked without anyone adding it to a list.
- A variable the check cannot resolve fails the test and names the variable, rather than counting it as zero.
- The check is an estimate. Shopify's own number, logged by `ShopifyQueryCostReporter`, stays the authority. The
  appendix records how close the estimate came to the measured cost.


## Edge cases

- A fragment or an inline fragment: counted as if it were inlined. None exist today.
- A plain list field that is not a connection, such as `Order.fulfillments` or `Fulfillment.trackingInfo`: Shopify's
  rule for these must be confirmed during the human step. Until then the check counts such a list at the
  `first`/`limit` argument it is given, or as one object when it takes none, and says so in a comment.


## Reuse inventory

- `SHOPIFY_QUERY_COST_CAP`, `QUERY_COST_WARNING_THRESHOLD` (`lib/shopify/graphql/ShopifyQueryCostReporter.kt`).
- The page-size constants in `lib/shopify/graphql/HttpShopifyGraphqlService.kt` and `PRODUCT_VARIANTS_PAGE_SIZE`.
  They are `private` today; the check needs them, so they become `internal`.
- The `.graphql` text reading that `ArchitectureTest` already does for its "every declared variable is used" rule.
- `toShopifyQueryCostOrNull` for reading `extensions.cost` from the captured answer.


## Open questions

- **Parsing the operations.** Reading them with a small hand-written walker over the `.graphql` text means no new
  dependency, but it is about 150 lines of test code. `graphql-java`'s parser would be exact, but it would be a test
  dependency, which needs your approval. It may already be on the test classpath through `graphql-kotlin`; to check.
- Should the check also run over the schema, to know which fields are connections, or is the `edges`/`node`/`pageInfo`
  shape in the operation enough? The shape is enough for every operation today.
