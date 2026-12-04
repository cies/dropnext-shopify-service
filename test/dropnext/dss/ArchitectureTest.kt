package dropnext.dss

import com.lemonappdev.konsist.api.architecture.KoArchitectureCreator.assertArchitecture
import com.lemonappdev.konsist.api.architecture.Layer
import com.lemonappdev.konsist.api.declaration.KoClassDeclaration
import dropnext.dss.testutil.helper.assertNoOffenders
import dropnext.dss.testutil.helper.filesOutside
import dropnext.dss.testutil.helper.filesUnder
import dropnext.dss.testutil.helper.forbiddenImports
import dropnext.dss.testutil.helper.normalizedPath
import dropnext.dss.testutil.helper.pathContainsAllowListEntry
import dropnext.dss.testutil.helper.projectRoot
import dropnext.dss.testutil.helper.srcFiles
import dropnext.dss.testutil.helper.srcScope
import dropnext.dss.testutil.helper.staleAllowListEntries
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test


/**
 * The conventions of `src/` that can be checked mechanically: the package layers, the reflection ban,
 * the secret contract and the boundaries `CLAUDE.md` states in prose.
 *
 * A rule reads the parsed declarations (`srcScope`) wherever Konsist models what it is about.
 * Konsist does not model call sites, so the few rules about a call read the code as text,
 * with the comments blanked: a comment explaining why a file avoids a construct is not the construct.
 *
 * Two rules hold the naming of ids (an `Id` is minted by DropNext, a `Ref` by another system, see "Naming" in
 * `CLAUDE.md`):
 *   - a value class named for Shopify names its identifier a `Ref`, never an `Id`;
 *   - every key of the contract's copy that ends in `_id` or `_ids` is one of DropNext's ids.
 */
class ArchitectureTest {

  /**
   * Our packages form a stack whose arrows point one way only.
   * `lib` could be lifted out into a library of its own, so it may not reach into application code,
   * and its packages may not reach into each other (only into the generic `lib/json`, `lib/crypto`, `lib/slf4j`).
   * `domain` is the vocabulary everything shares and depends on nothing of ours.
   * The generated `contract` lives under `build/`, outside this scope, so every layer may import it.
   */
  @Test
  fun `the project's packages have correct dependencies on each other`() {
    srcScope.assertArchitecture {
      val boot = Layer("boot", "dropnext.dss.boot..")
      val bootConfig = Layer("boot/config", "dropnext.dss.boot.config..")
      val bootWarmup = Layer("boot/warmup", "dropnext.dss.boot.warmup..")
      val domain = Layer("domain", "dropnext.dss.domain..")
      val handler = Layer("handler", "dropnext.dss.handler..")
      val mapper = Layer("mapper", "dropnext.dss.mapper..")
      val path = Layer("path", "dropnext.dss.path..")
      val presentation = Layer("presentation", "dropnext.dss.presentation..")
      val routing = Layer("routing", "dropnext.dss.routing..")
      val workflow = Layer("workflow", "dropnext.dss.workflow..")
      val lib = Layer("lib", "dropnext.dss.lib..")
      val libShopify = Layer("lib/shopify", "dropnext.dss.lib.shopify..")
      val libMonolith = Layer("lib/monolith", "dropnext.dss.lib.monolith..")
      val libKtor = Layer("lib/ktor", "dropnext.dss.lib.ktor..")
      val libJson = Layer("lib/json", "dropnext.dss.lib.json..")
      val libCrypto = Layer("lib/crypto", "dropnext.dss.lib.crypto..")
      val libSlf4j = Layer("lib/slf4j", "dropnext.dss.lib.slf4j..")
      val libLogflare = Layer("lib/logflare", "dropnext.dss.lib.logflare..")

      val applicationLayers = setOf(boot, handler, mapper, path, presentation, routing, workflow)

      domain.doesNotDependOn(applicationLayers + lib)
      lib.doesNotDependOn(applicationLayers)
      libShopify.doesNotDependOn(libMonolith, libKtor)
      libMonolith.doesNotDependOn(libShopify, libKtor)
      libKtor.doesNotDependOn(libShopify, libMonolith)
      libJson.doesNotDependOn(domain, libShopify, libMonolith, libKtor, libCrypto, libSlf4j)
      libCrypto.doesNotDependOn(domain, libShopify, libMonolith, libKtor, libJson, libSlf4j)
      libSlf4j.doesNotDependOn(domain, libShopify, libMonolith, libKtor, libJson, libCrypto)
      // The log shipper runs on its own thread with its own HTTP client,
      // so logging a failure cannot re-enter the code that failed.
      libLogflare.doesNotDependOn(libShopify, libMonolith, libKtor, libJson, libCrypto, libSlf4j)
      // The handlers may read `boot`, but it wires nothing of theirs.
      // The config is read before any of `lib` is built, so it reaches none of it.
      // The two halves know nothing of each other, so a test runs the warm-up without a `Config`.
      boot.doesNotDependOn(handler, mapper, presentation, routing, workflow)
      bootConfig.doesNotDependOn(bootWarmup, lib)
      bootWarmup.doesNotDependOn(bootConfig)
      mapper.doesNotDependOn(boot, handler, path, presentation, routing, workflow, libMonolith, libKtor)
      path.doesNotDependOn(boot, handler, mapper, presentation, routing, workflow, lib)
      workflow.doesNotDependOn(boot, handler, path, presentation, routing) // never the HTTP or view layers
      routing.doesNotDependOn(boot, mapper, presentation, workflow) // routing wires handlers, not views
      presentation.doesNotDependOn(boot, handler, mapper, path, routing, workflow, lib) // data in, HTML out
    }
  }

  // ---------- what a layer may import from outside the project ----------

  /** A domain function returns its answer and does not narrate it, so not even a logger. */
  @Test
  fun `domain depends on no framework`() {
    val frameworks = listOf("io.ktor.", "com.expediagroup.", "io.github.oshai.")
    assertNoOffenders(
      "domain files import a framework",
      forbiddenImports(srcScope.filesUnder("/dropnext/dss/domain/")) { name -> frameworks.any(name::startsWith) },
      "Move the framework-facing part to the layer that owns it and leave `domain` holding only the model.",
    )
  }

  /**
   * `Config` is read before the Logflare appender is attached, so a line it logged would reach stdout only:
   * it fails the boot instead. Seeing no coroutine and no Ktor type keeps `ConfigTest` a pure unit test.
   */
  @Test
  fun `boot_config reads the environment without a framework or a logger`() {
    val forbidden = listOf("io.ktor.", "kotlinx.coroutines.", "io.github.oshai.", "org.slf4j.", "ch.qos.logback.")
    assertNoOffenders(
      "config files import a framework or a logger",
      forbiddenImports(srcScope.filesUnder("/dropnext/dss/boot/config/")) { name -> forbidden.any(name::startsWith) },
      "Fail the boot with an error instead of logging, and build what needs a framework in `dssDependencies` or `main`.",
    )
  }

  /**
   * The warm-up reaches the request pipeline over loopback, through a real client, because that is what warms it:
   * the CIO parser, `CallId`, `CallLogging`, `StatusPages` and the HMAC all run once.
   * Calling a route or handling an `ApplicationCall` directly would skip every one of them.
   */
  private val allowedKtorServerImportsInBootWarmup = listOf(
    "io.ktor.server.application.Application", // `startWarmUp` extends it, to subscribe to its monitor.
    "io.ktor.server.application.ApplicationStarted", // Starts the outbound part, which needs only the graph.
    "io.ktor.server.application.ServerReady", // The inbound part waits for the socket to be bound.
  )

  @Test
  fun `boot_warmup sees no more of the Ktor server than the application lifecycle`() {
    val offenders = forbiddenImports(srcScope.filesUnder("/dropnext/dss/boot/warmup/")) { name ->
      name.startsWith("io.ktor.server.") && name !in allowedKtorServerImportsInBootWarmup
    }
    assertNoOffenders(
      "warm-up files import Ktor server types",
      offenders,
      "Warm the pipeline through `WarmUpLoopbackService`; a lifecycle event goes in allowedKtorServerImportsInBootWarmup.",
    )
  }

  /** Workflows may make HTTP calls, through `io.ktor.client`, but never handle an inbound request. */
  @Test
  fun `workflow package must not depend on Ktor server or HTTP request types`() {
    val forbidden = listOf("io.ktor.server.", "io.ktor.http.")
    assertNoOffenders(
      "workflow files import Ktor server or HTTP types",
      forbiddenImports(srcScope.filesUnder("/dropnext/dss/workflow/")) { name -> forbidden.any(name::startsWith) },
      "Workflows must not handle HTTP requests; pass the extracted values instead.",
    )
  }

  /** The view takes data in and answers a string, so it is tested without any transport. */
  @Test
  fun `presentation layer does not know about Ktor server or HTTP client`() {
    val forbidden = listOf("io.ktor.server.", "io.ktor.client.", "io.ktor.http.")
    assertNoOffenders(
      "presentation files import Ktor",
      forbiddenImports(srcScope.filesUnder("/dropnext/dss/presentation/")) { name -> forbidden.any(name::startsWith) },
      "Keep presentation a pure view layer: a report in, an HTML string out.",
    )
  }

  /**
   * The interface answers the `Order` and `Product` snapshots and takes two generated enums,
   * so the layers that walk those may see the generated types; everything else programs against the interface.
   */
  private val graphqlGeneratedAllowList = listOf(
    "/dropnext/dss/lib/shopify/", // Constructs and runs every Graphql operation.
    "/dropnext/dss/domain/fulfillment/", // Matches shipments against the order's fulfillment orders.
    "/dropnext/dss/mapper/", // Maps the snapshots into the monolith contract DTOs.
    "/dropnext/dss/workflow/", // Plans mutations from the snapshots and hands the enums back in.
  )

  @Test
  fun `forbid dropnext-graphql-generated imports outside lib_shopify, the translation boundaries and the workflows`() {
    val offenders = forbiddenImports(srcScope.filesOutside(graphqlGeneratedAllowList)) { name ->
      name.startsWith("dropnext.graphql.generated.")
    }
    assertNoOffenders(
      "these files import Graphql-generated types",
      offenders,
      "Go through the ShopifyGraphqlService methods; a new layer needs a graphqlGeneratedAllowList entry with its reason.",
    )
  }

  /**
   * Read from the imports, so every use of the default instance or the builder is seen.
   * A fully qualified use is not, but the code style asks for an import.
   */
  private val jsonInstanceAllowList = listOf(
    "/dropnext/dss/lib/json/", // Where `AppJson`, `MonolithJson` and `ContractJson` are built.
    // Encodes plain `JsonObject` trees, where no setting applies, and may not depend on `lib/json`.
    "/dropnext/dss/lib/logflare/",
    // Only parses a tree with the default, strict instance, and `boot/config` may not depend on `lib/json`.
    "/dropnext/dss/boot/config/layerSecretsJson.kt",
  )

  @Test
  fun `forbid ad-hoc Json instances outside lib_json`() {
    val json = "kotlinx.serialization.json.Json"
    val offenders = forbiddenImports(srcScope.filesOutside(jsonInstanceAllowList)) { name ->
      name == json || name.startsWith("$json.")
    }
    assertNoOffenders(
      "these files build their own Json instance or use the default one",
      offenders,
      "Reuse AppJson, MonolithJson or ContractJson, or add a shared singleton to lib/json for a genuinely new config.",
    )
  }

  /**
   * `call.respond(body)` encodes with `AppJson`, which drops a `null`.
   * The contract marks fields such as `sku` required *and* nullable,
   * so on the monolith's side a dropped key is a missing field and fails the decode.
   */
  private val contractRespondingFiles = listOf(
    "/dropnext/dss/handler/MonolithWebhookHandlers.kt", // Every monolith-facing route's success answer.
    "/dropnext/dss/handler/ShopifyStoreHandlers.kt", // The store status and the webhook registration.
    "/dropnext/dss/lib/ktor/DssError.kt", // `respondError`: the contract's error bodies.
  )

  @Test
  fun `the monolith's answers are encoded by respondContract`() {
    val files = srcScope.files.filter { pathContainsAllowListEntry(it.path, contractRespondingFiles) }
    assertNoOffenders(
      "these files answer the monolith with `respond`",
      forbiddenImports(files) { name -> name == "io.ktor.server.response.respond" },
      "Use `respondContract` from dropnext.dss.lib.ktor, which encodes with ContractJson.",
    )
  }

  /**
   * The MDC is thread-local and a coroutine resumes on whatever thread is free:
   * a plain `MDC.put` leaks into whatever the thread runs next. `withMdcEntries` gets that right.
   */
  private val mdcAccessAllowList = listOf(
    "/dropnext/dss/lib/slf4j/", // Holds the keys and `withMdcEntries`.
  )

  @Test
  fun `only lib_slf4j touches the MDC directly`() {
    val mdcImports = setOf("org.slf4j.MDC", "kotlinx.coroutines.slf4j.MDCContext")
    assertNoOffenders(
      "these files touch the MDC directly",
      forbiddenImports(srcScope.filesOutside(mdcAccessAllowList)) { name -> name in mdcImports },
      "Use `withMdcEntries` or `currentTraceId` from dropnext.dss.lib.slf4j.",
    )
  }

  // ---------- call sites, read as text ----------

  /** The files whose code matches [call], outside [allowList]. */
  private fun filesCalling(call: Regex, allowList: List<String> = emptyList()): List<String> =
    srcFiles
      .filterNot { pathContainsAllowListEntry(it.path, allowList) }
      .filter { call.containsMatchIn(it.code) }
      .map { it.path }

  /**
   * `/health` answers `503` until `Readiness.markReady()`, which keeps a cold task out of the load balancer's rotation.
   * Any caller but `startWarmUp`, after the warm-up, opens that gate early, and the new task's first webhook times out.
   */
  @Test
  fun `only startWarmUp marks the service ready`() {
    val markReadyCall = Regex("""(?<!fun )\bmarkReady\s*\(""")
    assertNoOffenders(
      "these files mark the service ready",
      filesCalling(markReadyCall, listOf("/src/dropnext/dss/boot/warmup/startWarmUp.kt")),
      "Only `startWarmUp` may; put the work that must precede traffic in the `WarmUp`.",
    )
  }

  /**
   * Reflection needs no import in Kotlin (`javaClass` and `::class.java` are members), so this reads the code.
   * What the compiler resolves stays allowed: a `KClass` type token, a `KProperty` in a delegate, `typeOf`.
   */
  @Test
  fun `forbid use of JVM reflection`() {
    val reflection = Regex(
      listOf(
        """\bjava\.lang\.reflect\.""",
        """::class\s*\.\s*java\b""",
        """\.javaClass\b(?!\s*\.\s*simpleName\b)""", // A class's name in a message is not introspection.
        """\bClass\s*\.\s*forName\s*\(""",
        """\.get(?:Declared)?(?:Method|Field|Constructor)s?\s*\(""",
        """\.newInstance\s*\(""",
        """\bkotlin\.reflect\.(?:full|jvm)\b""",
        """::class\s*\.\s*(?:members|constructors|primaryConstructor|declared\w*|member\w*)\b""",
        """\.callBy\s*\(""",
      ).joinToString("|"),
    )
    assertNoOffenders(
      "these files use JVM reflection",
      filesCalling(reflection),
      "Avoid it. If it is unavoidable, exempt the file here with a one-line reason.",
    )
  }

  /** One shared client keeps the engine config and OkHttp's connection pool the same for every call. */
  @Test
  fun `forbid ad-hoc HttpClient construction outside httpClientBuilders`() {
    assertNoOffenders(
      "these files construct their own HttpClient",
      filesCalling(Regex("""\bHttpClient\s*\("""), httpClientConstructionAllowList),
      "Inject the shared client that `createSharedHttpClient()` builds.",
    )
  }

  private val httpClientConstructionAllowList = listOf(
    "/dropnext/dss/lib/ktor/httpClientBuilders.kt", // Builds the shared client and the monolith client derived from it.
  )

  /** So the README's variable table and the code cannot disagree about which variables exist. */
  @Test
  fun `only Config reads the process environment`() {
    assertNoOffenders(
      "these files read the process environment directly",
      filesCalling(Regex("""\bSystem\s*\.\s*getenv\b"""), listOf("/src/dropnext/dss/boot/config/Config.kt")),
      "Declare the variable in `Config` and read it from there.",
    )
  }

  // ---------- declarations ----------

  private val secrets: List<KoClassDeclaration> by lazy { srcScope.files.single { it.name == "Secrets" }.classes() }

  private fun KoClassDeclaration.isSerializable(): Boolean = hasAnnotationWithName("Serializable")

  /** A secret that serialized itself into a payload, or printed itself into a log line, would be invisible in review. */
  @Test
  fun `every secret type redacts its toString and is not Serializable`() {
    assert(secrets.size >= 4) // Guards against the sweep silently walking an empty list.
    val offenders = secrets.mapNotNull { secret ->
      val redacts = secret.functions().any { it.name == "toString" && it.text.endsWith("\"***\"") }
      when {
        secret.isSerializable() -> "${secret.name} is @Serializable"
        secret.parents().isNotEmpty() -> "${secret.name} implements ${secret.parents().map { it.name }}"
        !redacts -> "${secret.name} does not redact its toString"
        else -> null
      }
    }
    assertNoOffenders(
      "these types in domain/Secrets.kt break the secret contract",
      offenders,
      "A secret implements no interface, is not @Serializable and renders as \"***\".",
    )
  }

  /** `@Serializable` is not inherited, so a DTO with a secret-typed property would serialize the secret itself. */
  @Test
  fun `no serializable class in src carries a secret as a property`() {
    val secretNames = secrets.map { it.name }.toSet()
    val offenders = srcScope.classes().filter { it.isSerializable() }.flatMap { dto ->
      // Constructor-defined properties included.
      dto.properties(includeNested = false)
        .filter { it.type?.text?.removeSuffix("?") in secretNames }
        .map { "${dto.name}.${it.name}: ${it.type?.text} in ${dto.path}" }
    }
    assertNoOffenders(
      "these @Serializable classes carry a secret as a property",
      offenders,
      "Keep the property a String and wrap it after the boundary.",
    )
  }

  /**
   * `AppJson` has no naming strategy, so a property without `@SerialName` goes on the wire under its Kotlin name.
   * The generated contract DTOs live under `build/`, outside this scope.
   */
  @Test
  fun `serializable classes spell their JSON keys in snake_case`() {
    val snakeCase = Regex("""[a-z][a-z0-9]*(?:_[a-z0-9]+)*""")
    val offenders = srcScope.classes().filter { it.isSerializable() }.flatMap { dto ->
      dto.primaryConstructor?.parameters.orEmpty()
        .filter { it.isVal || it.isVar }
        .mapNotNull { property ->
          val key = property.annotations.firstOrNull { it.name == "SerialName" }?.arguments?.firstOrNull()?.value
          when {
            key == null && property.name.any(Char::isUpperCase) -> "${dto.name}.${property.name} has no @SerialName"
            key != null && !snakeCase.matches(key) -> "${dto.name}.${property.name} is named \"$key\""
            else -> null
          }
        }
    }
    assertNoOffenders(
      "these @Serializable properties do not spell their JSON key in snake_case",
      offenders,
      "Annotate a multi-word property with @SerialName(\"snake_case_name\").",
    )
  }

  /** The id-naming rules' fixtures run before the rules, so a matcher that broke cannot pass silently. */
  @Test
  fun `the id-naming rules recognize their own examples`() {
    val names = listOf("ShopifyThingId", "ShopifyThingRef", "ShopifyAdminToken", "ShopifyThingIds", "StoreId")
    assert(shopifyIdValueClassNames(names) == listOf("ShopifyThingId", "ShopifyThingIds"))

    val document = """
      {"paths": {"/x": {"get": {"parameters": [{"name": "shopify_thing_id", "in": "query"}]}}},
       "components": {"schemas": {"Body": {"properties":
         {"store_id": {}, "trace_id": {}, "shopify_thing_ref": {}, "shopify_other_ids": {}, "id": {}, "paid": {}}}}}}
    """
    assert(foreignIdKeysOf(document) == listOf("id", "shopify_other_ids", "shopify_thing_id"))
  }

  /**
   * A reader cannot tell which ids a key of ours may hold by looking at a `Long`: the type says it. Shopify's ids are
   * `Ref`s, so `ShopifyOrderId` would read as an id DropNext minted. The secrets (`ShopifyAdminToken`) are no ids.
   */
  @Test
  fun `a value class named for Shopify names its identifier a Ref`() {
    val valueClassNames = srcScope.classes().filter { it.hasValueModifier }.map { it.name }
    assert("ShopifyOrderRef" in valueClassNames) // The scope sees the value classes at all.
    assertNoOffenders(
      "these value classes are named for Shopify but end in Id",
      shopifyIdValueClassNames(valueClassNames),
      "Shopify minted the value: rename the class to …Ref, and the names that hold it with it.",
    )
  }

  /**
   * The monolith's document checks its own keys; this checks the copy the DSS compiles against, so a key that names a
   * Shopify id `…_id` fails here as well: in the DSS every id but the monolith's own is Shopify's.
   * A bare `id` fails too: it does not say whose it is, and a webhook subscription's Shopify gid went out as one.
   */
  @Test
  fun `every _id key of the contract's copy is one of DropNext's ids`() {
    val document = File(projectRoot, "src/resources/monolith-dss-openapi.json").readText()
    assert("shopify_order_ref" in document) // The document read is the contract.
    assertNoOffenders(
      "these keys of monolith-dss-openapi.json are a bare id, or end in _id without being DropNext's ids",
      foreignIdKeysOf(document),
      "A Shopify id is a _ref, on both sides of the contract; a new id of DropNext's goes on dropNextIdKeys.",
    )
  }

  private val shopifyIdName = Regex("""^Shopify\w*Ids?$""")

  private fun shopifyIdValueClassNames(names: List<String>): List<String> = names.filter(shopifyIdName::matches).sorted()

  /**
   * The keys of the contract that are DropNext's ids: the monolith's store, the trace of a unit of work, and the row
   * the monolith records a Shopify privacy request in (its own key, though the name starts with Shopify's).
   */
  private val dropNextIdKeys = setOf("store_id", "trace_id", "shopify_privacy_request_id")

  /**
   * The property keys and parameter names of an OpenAPI [document] that are a bare `id`/`ids`, or end in `_id`/`_ids`
   * and are not DropNext's.
   */
  private fun foreignIdKeysOf(document: String): List<String> {
    val keys = mutableSetOf<String>()
    fun walk(element: JsonElement) {
      when (element) {
        is JsonObject -> {
          (element["properties"] as? JsonObject)?.keys?.let(keys::addAll)
          if ("in" in element) (element["name"] as? JsonPrimitive)?.content?.let(keys::add)
          element.values.forEach(::walk)
        }
        is JsonArray -> element.forEach(::walk)
        else -> Unit
      }
    }
    walk(Json.parseToJsonElement(document))
    return keys.filter { Regex("""(^|_)ids?$""").containsMatchIn(it) && it !in dropNextIdKeys }.sorted()
  }

  /** Mirrors `ij_kotlin_packages_to_use_import_on_demand` in `.editorconfig`. */
  private val allowedWildcardImportPackages = listOf(
    "kotlinx.html", // The HTML-builder eDSL, one function per tag and attribute.
  )

  @Test
  fun `main sources do not use wildcard imports`() {
    val offenders = srcScope.files.flatMap { file ->
      file.imports
        .filter { it.isWildcard && it.name !in allowedWildcardImportPackages }
        .map { "${file.path}: ${it.name}.*" }
    }
    assertNoOffenders("these files use wildcard imports", offenders, "Import each name explicitly.")
  }

  /** The contract DTOs and `OutBoundMonolithPaths` are generated into `build/`; a hand-written copy drifts from the spec. */
  @Test
  fun `the generated contract code is not hand-written`() {
    val contractFiles = srcScope.files.filter { "/dropnext/dss/contract/" in normalizedPath(it.path) }.map { it.path }
    val pathObjects = srcScope.objects().filter { it.name == "OutBoundMonolithPaths" }.map { it.path }
    assertNoOffenders(
      "these files hand-write generated contract code",
      contractFiles + pathObjects,
      "Change monolith-dss-openapi.json and let openApiGenerate and generateOutBoundMonolithPaths produce it.",
    )
  }

  /**
   * The test mirror rule relies on it, and so does a reader looking for `installShop` under `workflow/`.
   * A PascalCase file may also group a family of types (`Secrets.kt`) or declare one top-level value (`AppJson.kt`).
   */
  @Test
  fun `a file of top-level functions is named lowerCamel and a file of types PascalCase`() {
    val offenders = srcScope.files.mapNotNull { file ->
      val types = file.classes(includeNested = false, includeLocal = false).map { it.name } +
        file.interfaces(includeNested = false).map { it.name } +
        file.objects(includeNested = false).map { it.name }
      val declaresValueNamedAfterFile = file.properties(includeNested = false).any { it.name == file.name }
      val startsUpper = file.name.first().isUpperCase()
      when {
        startsUpper && types.isEmpty() && !declaresValueNamedAfterFile ->
          "${file.path}: PascalCase but declares no type; name it lowerCamel after its main function"
        !startsUpper && file.name.replaceFirstChar(Char::uppercaseChar) in types ->
          "${file.path}: lowerCamel but its main declaration is a type; name it PascalCase"
        else -> null
      }
    }
    assertNoOffenders("these files break the file naming rule", offenders, "Rename the file.")
  }

  /**
   * Shopify refuses an operation that declares a variable it never uses, on every call.
   * Neither the client generator nor the fakes apply that rule, so without this check production sees it first.
   * Text, because these are `.graphql` files.
   */
  @Test
  fun `every variable a Graphql operation declares is used in it`() {
    val operationFiles = File(projectRoot, "src/resources").listFiles { file -> file.extension == "graphql" }.orEmpty()
    assert(operationFiles.isNotEmpty()) // After a move of the operations the sweep below would pass on nothing.
    val declaration = Regex("""\$(\w+)\s*:""")
    val offenders = operationFiles.sortedBy { it.name }.flatMap { file ->
      val text = Regex("#[^\n]*").replace(file.readText(), "")
      val header = text.substringBefore('{')
      val body = text.substring(header.length)
      declaration.findAll(header)
        .map { it.groupValues[1] }
        .filterNot { name -> Regex("""\$$name\b""").containsMatchIn(body) }
        .map { name -> "${file.name}: \$$name" }
        .toList()
    }
    assertNoOffenders("these Graphql variables are declared but never used", offenders, "Use them or drop them.")
  }

  @Test
  fun `every allowlist entry still matches something in src`() {
    val pathAllowLists = mapOf(
      "jsonInstanceAllowList" to jsonInstanceAllowList,
      "contractRespondingFiles" to contractRespondingFiles,
      "graphqlGeneratedAllowList" to graphqlGeneratedAllowList,
      "mdcAccessAllowList" to mdcAccessAllowList,
      "httpClientConstructionAllowList" to httpClientConstructionAllowList,
    )
    val importAllowLists = mapOf(
      "allowedKtorServerImportsInBootWarmup" to allowedKtorServerImportsInBootWarmup,
      "allowedWildcardImportPackages" to allowedWildcardImportPackages,
    )
    val imports = srcScope.files.flatMap { it.imports }.map { it.name }
    val stale = staleAllowListEntries(pathAllowLists, srcFiles.map { it.path }) +
      importAllowLists.flatMap { (listName, entries) -> entries.filterNot { it in imports }.map { "$listName: $it" } }
    assertNoOffenders("these allowlist entries match nothing in src/", stale, "Drop the stale exemption.")
  }
}
