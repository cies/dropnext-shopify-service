package dropnext.dss

import com.lemonappdev.konsist.api.declaration.KoAnnotationDeclaration
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import dropnext.dss.testutil.helper.assertNoOffenders
import dropnext.dss.testutil.helper.filesOutside
import dropnext.dss.testutil.helper.filesUnder
import dropnext.dss.testutil.helper.forbiddenImports
import dropnext.dss.testutil.helper.normalizedPath
import dropnext.dss.testutil.helper.pathContainsAllowListEntry
import dropnext.dss.testutil.helper.srcScope
import dropnext.dss.testutil.helper.staleAllowListEntries
import dropnext.dss.testutil.helper.testFiles
import dropnext.dss.testutil.helper.testScope
import org.junit.jupiter.api.Test


/**
 * The conventions of `test/` itself. The suite is what tells us the rest is right, so its own rot has to be caught
 * mechanically too: a fake that records in a shape of its own, a test that spins up a server the production module
 * already provides, an assertion loose enough to pass on the wrong answer.
 *
 * As in `ArchitectureTest`, a rule reads the parsed declarations where Konsist models them, and the code as text
 * only for a call site or an expression.
 */
class TestSuiteArchitectureTest {

  private val testutil = "/test/dropnext/dss/testutil/"

  private fun KoFileDeclaration.isInfrastructure(): Boolean = testutil in normalizedPath(path)

  private val testFilesNotInfrastructure by lazy { testScope.files.filterNot { it.isInfrastructure() } }

  private val annotations: List<KoAnnotationDeclaration> by lazy {
    testScope.classes().flatMap { it.annotations } + testScope.functions().flatMap { it.annotations }
  }

  // ---------- which libraries a test is written against ----------

  /**
   * Power-assert prints every intermediate value, which a one-line `assertEquals` failure does not.
   * `kotlin.test` is a second spelling of JUnit's annotations on the JVM, and drags its assertions into scope.
   * A fake is a class implementing our own interface, so no mocking library either.
   */
  private val forbiddenLibraries = mapOf(
    "org.junit.jupiter.api.Assertions" to "Use Kotlin's `assert(...)`.",
    "org.junit.jupiter.api.assert" to "Use Kotlin's `assert(...)`.", // The Kotlin extensions such as `assertThrows`.
    "org.junit.Assert" to "Use Kotlin's `assert(...)`.",
    "kotlin.test" to "Use `org.junit.jupiter.api.Test`, `@BeforeEach` / `@AfterEach` and Kotlin's `assert(...)`.",
    "io.mockk" to "Write a fake in testutil/fake/ that implements the interface (`RecordingFake`).",
    "org.mockito" to "Write a fake in testutil/fake/ that implements the interface (`RecordingFake`).",
  )

  @Test
  fun `test code uses no JUnit assertion, kotlin_test or mocking library`() {
    val importOffenders = testScope.files.flatMap { file ->
      file.imports.mapNotNull { imported ->
        val remedy = forbiddenLibraries.entries.firstOrNull { imported.name.startsWith(it.key) }?.value
        remedy?.let { "${file.path}: ${imported.name}. $it" }
      }
    }
    // An annotation can name `kotlin.test` without an import.
    val annotationOffenders = annotations
      .filter { it.text.startsWith("@kotlin.test.") }
      .map { "${it.path}: ${it.text}. ${forbiddenLibraries.getValue("kotlin.test")}" }
    assertNoOffenders(
      "these test files use a library the suite does not",
      importOffenders + annotationOffenders,
      "One spelling per thing, and no dependency the policy in CLAUDE.md has not accepted.",
    )
  }

  /**
   * An assertion that accepts two statuses passes when the endpoint answers the wrong one.
   * Two shapes: an alternative of `HttpStatusCode`s, and a comparison that is not an equality.
   * Text, because Konsist does not model expressions; an `assert(` spread over several lines goes unseen.
   */
  @Test
  fun `no assertion accepts more than one HTTP status`() {
    val statusAlternatives = Regex("""\|\||\bsetOf\(|\blistOf\(""")
    val statusRange = Regex("""\bstatus\s*(?:!=|!?in\b)|\bstatus\s*\.\s*(?:isSuccess\s*\(|value\s*(?:[<>]|!=|!?in\b))""")
    val offenders = testFiles.flatMap { file ->
      file.code.lines().withIndex()
        .filter { (_, line) ->
          val trimmed = line.trim()
          val alternatives = "HttpStatusCode" in trimmed && statusAlternatives.containsMatchIn(trimmed)
          trimmed.startsWith("assert(") && (alternatives || statusRange.containsMatchIn(trimmed))
        }
        .map { (index, line) -> "${file.path}:${index + 1}  ${line.trim()}" }
    }
    assertNoOffenders(
      "these assertions accept more than one HTTP status",
      offenders,
      "Assert the one status the endpoint must answer. If two are genuinely possible, the test is really two tests.",
    )
  }

  // ---------- how a test waits ----------

  /**
   * A sleep waits for a guess: too short is flaky, long enough makes every run pay. `awaitUntil` waits for the fact.
   * `testutil/` is exempt: the bounded waits live there, and a fake plays a slow upstream there.
   * Text, because it is a call.
   */
  @Test
  fun `a test waits for a condition, not for a sleep`() {
    val sleep = Regex("""\bThread\s*\.\s*sleep\s*\(""")
    val offenders = testFiles
      .filterNot { testutil in it.path }
      .filter { sleep.containsMatchIn(it.code) }
      .map { it.path }
    assertNoOffenders(
      "these tests sleep",
      offenders,
      "Wait with `awaitUntil { … }` or `awaitUntilBlocking { … }` and assert what it answers.",
    )
  }

  private val runTestAllowList = listOf(
    // The webhook budget is made of durations, so how long the policy would have waited is the assertion.
    "/test/dropnext/dss/handler/MirrorWithinBudgetTest.kt",
  )

  /** Under `runTest` every `delay` is skipped: right for code whose subject is elapsed time, a hidden wait elsewhere. */
  @Test
  fun `only a test about elapsed time runs under virtual time`() {
    assertNoOffenders(
      "these tests run under virtual time",
      forbiddenImports(testScope.filesOutside(runTestAllowList)) { it == "kotlinx.coroutines.test.runTest" },
      "Use `runBlocking`. If elapsed time is what the test is about, add it to runTestAllowList with the reason.",
    )
  }

  // ---------- where test code lives and what it is called ----------

  @Test
  fun `a test file is named after the class it declares`() {
    val offenders = testFilesNotInfrastructure.mapNotNull { file ->
      val declared = file.classes(includeNested = false, includeLocal = false).map { it.name }
      when {
        declared.isEmpty() -> "${file.path}: declares no test class"
        declared.size > 1 -> "${file.path}: declares ${declared.size} top-level classes ($declared)"
        declared.single() != file.name -> "${file.path}: declares ${declared.single()}"
        else -> null
      }
    }
    assertNoOffenders(
      "these test files are not named after the class they declare",
      offenders,
      "One test class per file, named the same. A `lowerCamel.kt` source of top-level functions gets a `PascalCaseTest.kt`.",
    )
  }

  @Test
  fun `test infrastructure lives under testutil`() {
    val offenders = testFiles.mapNotNull { file ->
      val isTest = file.name.endsWith("Test")
      val isInfrastructure = testutil in file.path
      when {
        isTest && isInfrastructure -> "${file.path}: a test under testutil/"
        !isTest && !isInfrastructure -> "${file.path}: not a test and not under testutil/"
        else -> null
      }
    }
    assertNoOffenders(
      "these files sit on the wrong side of the test / infrastructure split",
      offenders,
      "A `*Test.kt` mirrors a source file in its package; everything else goes under `testutil/{fake,fixture,helper}/`.",
    )
  }

  private val mirrorSourceAllowList = listOf(
    // Meta-tests: they enforce project-wide rules rather than exercise one source file.
    "/test/dropnext/dss/ArchitectureTest.kt",
    "/test/dropnext/dss/TestSuiteArchitectureTest.kt",
  )

  /** Catches a test left behind by a rename of its subject. */
  @Test
  fun `every test file has a matching source file in the mirrored package`() {
    val srcPaths = srcScope.files.map { normalizedPath(it.path) }.toSet()
    val offenders = testFiles
      .filter { it.name.endsWith("Test") }
      .filterNot { pathContainsAllowListEntry(it.path, mirrorSourceAllowList) }
      .mapNotNull { file ->
        val stem = file.name.removeSuffix("Test")
        val mirroredDir = file.path.substringBeforeLast("/").replace("/test/", "/src/")
        val pascal = "$mirroredDir/$stem.kt"
        val lowerCamel = "$mirroredDir/${stem.replaceFirstChar { it.lowercaseChar() }}.kt"
        if (pascal in srcPaths || lowerCamel in srcPaths) null else "${file.path}  (expected $pascal)"
      }
    assertNoOffenders(
      "these test files have no matching source file in the mirrored package",
      offenders,
      "Rename the test, move it to the mirrored package, or add it to mirrorSourceAllowList with a reason.",
    )
  }

  @Test
  fun `every allowlist entry names a file that exists`() {
    val allowLists = mapOf("mirrorSourceAllowList" to mirrorSourceAllowList, "runTestAllowList" to runTestAllowList)
    assertNoOffenders(
      "these allowlist entries name files that no longer exist",
      staleAllowListEntries(allowLists, testFiles.map { it.path }),
      "Drop the stale exemption.",
    )
  }

  // ---------- what a test may own ----------

  /**
   * A test that builds its own server tests its own wiring: the plugins `dssModule` installs (trace ids, status
   * pages, content negotiation, the auth guard) are absent from a hand-rolled route. The client is a call, read as text.
   */
  @Test
  fun `no test owns a server or an HTTP client`() {
    val serverOffenders = forbiddenImports(testFilesNotInfrastructure) { it == "io.ktor.server.engine.embeddedServer" }
    val clientConstructor = Regex("""\bHttpClient\s*\(""")
    val clientOffenders = testFiles
      .filterNot { testutil in it.path }
      .filter { clientConstructor.containsMatchIn(it.code) }
      .map { "${it.path}: constructs a client" }
    assertNoOffenders(
      "these tests construct their own server or HTTP client",
      serverOffenders + clientOffenders,
      "Use `withDssApp(deps)` for a request → response test and `testHttpClient()` for a client.",
    )
  }

  /**
   * A class-level hook pair is a resource's lifecycle spelled differently in every class, and easy to leave half
   * written. The `with…` helpers start and stop what a test needs; a field that must outlive the methods of a
   * `PER_CLASS` instance says so with JUnit's `@AutoClose`.
   */
  @Test
  fun `no test class owns a resource through a class-level lifecycle hook`() {
    val offenders = annotations
      .filter { it.name == "BeforeAll" || it.name == "AfterAll" }
      .map { "${it.path}: ${it.text}" }
    assertNoOffenders(
      "these test files set up or tear down through a class-level lifecycle hook",
      offenders,
      "Use the `with…` helpers in testutil/helper/, or mark the field `@AutoClose`.",
    )
  }

  /** Classes run concurrently, and companion state is shared by all of them. */
  @Test
  fun `test code keeps no mutable state in a companion object`() {
    val offenders = testScope.objects()
      .filter { it.hasCompanionModifier }
      .flatMap { companion -> companion.properties().filter { it.isVar }.map { "${companion.path}: var ${it.name}" } }
    assertNoOffenders(
      "these test files hold mutable state in a companion object",
      offenders,
      "Make it a property of the test class instead.",
    )
  }

  // ---------- the lock that makes a log assertion right ----------

  /**
   * JUnit matches resource keys by string, so a typo or a second spelling silently lets two tests that must not
   * overlap run together. `GLOBAL_LOG_REGISTRY` is the one key this suite has.
   */
  @Test
  fun `a resource lock names a constant, not a string literal`() {
    val offenders = annotations
      .filter { it.name == "ResourceLock" && '"' in it.text }
      .map { "${it.path}: ${it.text}" }
    assertNoOffenders(
      "these tests lock a resource by string literal",
      offenders,
      "Use `@ResourceLock(GLOBAL_LOG_REGISTRY)`.",
    )
  }

  /**
   * The root logger is global and every test writes to it, so `lines.single { … }` over what was captured holds only
   * while nothing else runs. Without the lock such a test passes alone and fails, rarely, once the suite gets busy.
   */
  @Test
  fun `a test that reads the root logger declares the global log lock`() {
    val readsTheLogger = Regex("""\bcapturingLogs\s*\{|\bSystem\s*\.\s*setErr\b|\blogbackContext\s*\(""")
    val offenders = testFilesNotInfrastructure.flatMap { file ->
      file.classes(includeNested = false, includeLocal = false).flatMap { testClass ->
        val classIsLocked = testClass.hasAnnotationWithName("ResourceLock")
        testClass.functions()
          .filter { it.hasAnnotationWithName("Test") && !it.hasAnnotationWithName("ResourceLock") && !classIsLocked }
          .filter { readsTheLogger.containsMatchIn(it.text) }
          .map { "${file.path}: ${it.name}" }
      }
    }
    assertNoOffenders(
      "these tests read the root logger without declaring the lock",
      offenders,
      "Add `@ResourceLock(GLOBAL_LOG_REGISTRY)` to the method, so it runs while nothing else writes to that logger.",
    )
  }

  // ---------- how a fake records ----------

  private val fakes by lazy { testScope.filesUnder("${testutil}fake/").flatMap { it.classes() } }

  /**
   * Three shapes for "what was this asked" means opening the fake before writing an assertion.
   * One `<method>Calls` list per method answers both "how often" and "with what", and `clear()` resets them all.
   */
  @Test
  fun `a fake records into RecordingFake lists, not counters or last-call fields`() {
    val offenders = fakes.flatMap { fake ->
      val properties = fake.properties(includeNested = false)
      val notRecordingFake = fake.name.startsWith("Fake") &&
        properties.any { it.name.endsWith("Calls") } &&
        !fake.hasParentWithName("RecordingFake")
      val otherShapes = properties.filter { "CallCount" in it.name || (it.isVar && it.name.matches(Regex("last[A-Z]\\w*"))) }
      listOfNotNull("${fake.name} records calls without implementing RecordingFake".takeIf { notRecordingFake }) +
        otherShapes.map { "${fake.name}.${it.name} is a counter or a last-call field" }
    }
    assertNoOffenders(
      "these fakes record in a shape of their own",
      offenders,
      "Implement `RecordingFake` and record into a `<method>Calls` list: `calls.size` is the count, `calls.single()` the input.",
    )
  }

  /** A fake server's recordings are written by its request thread and read by the test thread. */
  @Test
  fun `a fake server records into a concurrent collection`() {
    val recording = Regex("""\w*(?:Calls|calls|[Rr]equests)""")
    val offenders = fakes
      .filter { it.name.endsWith("Server") }
      .flatMap { server ->
        server.properties(includeNested = false)
          .filter { recording.matches(it.name) && it.value?.startsWith("mutableListOf") == true }
          .map { "${server.name}.${it.name}" }
      }
    assertNoOffenders(
      "these fake servers record into a non-concurrent collection",
      offenders,
      "Use `CopyOnWriteArrayList`.",
    )
  }

  // ---------- every outbound call is covered at the wire ----------

  /** Interface to the test class that has to name each of its methods. */
  private val outboundInterfaces = mapOf(
    "MonolithService" to "HttpMonolithServiceTest",
    "ShopifyGraphqlService" to "HttpShopifyGraphqlServiceTest",
    "ShopifyOAuthService" to "HttpShopifyOAuthServiceTest",
    "WarmUpLoopbackService" to "HttpWarmUpLoopbackServiceTest",
  )

  /**
   * Without a wire-level test, a renamed Graphql variable or a changed JSON key first fails a workflow test,
   * whose message points at the wrong layer. The rule sees names only: whether the case answers with data,
   * so the decoding runs, is for review.
   */
  @Test
  fun `every outbound call is named by a wire-level test`() {
    val offenders = outboundInterfaces.flatMap { (interfaceName, testName) ->
      val methods = srcScope.interfaces()
        .single { it.name == interfaceName }
        .functions(includeNested = false, includeLocal = false)
        .filterNot { it.hasBlockBody || it.hasExpressionBody }
        .map { it.name }
      if (methods.isEmpty()) return@flatMap listOf("$interfaceName declares no abstract method")
      val wireTest = testScope.classes().singleOrNull { it.name == testName }
        ?: return@flatMap listOf("$testName is missing: it is where $interfaceName is covered at the wire")
      val testNames = wireTest.functions().filter { it.hasAnnotationWithName("Test") }.map { it.name }
      methods
        .filter { method -> testNames.none { Regex("""^$method\b""").containsMatchIn(it) } }
        .map { "$interfaceName.$it has no @Test in $testName whose name starts with it" }
    }
    assertNoOffenders(
      "these outbound calls have no wire-level test",
      offenders,
      "Add a `@Test` to the Http* test whose name starts with the method, driving it against the fake server.",
    )
  }
}
