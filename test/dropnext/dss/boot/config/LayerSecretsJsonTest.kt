package dropnext.dss.boot.config

import org.junit.jupiter.api.Test


private const val SECRET_VALUE = "s3cr3t-value-never-printed"

private fun failureMessageOf(json: String): String {
  val failure = runCatching { layerSecretsJson(mapOf(SECRETS_JSON_VARIABLE to json)) }.exceptionOrNull()
  assert(failure is IllegalStateException)
  // A cause would print its own message, which quotes the input, in the stack trace.
  assert(failure?.cause == null)
  return failure?.message.orEmpty()
}

class LayerSecretsJsonTest {

  @Test
  fun `absent leaves the environment as it is`() {
    val env = mapOf("PORT" to "9999")
    val layered = layerSecretsJson(env)
    assert(layered.variables == env)
    assert(layered.secretsJsonKeys == null)
    assert(layered.overriddenSecretsJsonKeys.isEmpty())
  }

  @Test
  fun `blank leaves the environment as it is, without the variable`() {
    val layered = layerSecretsJson(mapOf("PORT" to "9999", SECRETS_JSON_VARIABLE to "  "))
    assert(layered.variables == mapOf("PORT" to "9999"))
    assert(layered.secretsJsonKeys == null)
  }

  @Test
  fun `a valid object adds its entries and reports their names sorted`() {
    val json = """{"SHOPIFY_APP_CLIENT_SECRET":"$SECRET_VALUE","LOGFLARE_API_KEY":"logflare-key"}"""
    val layered = layerSecretsJson(mapOf("PORT" to "9999", SECRETS_JSON_VARIABLE to json))
    assert(layered.variables == mapOf(
      "PORT" to "9999",
      "SHOPIFY_APP_CLIENT_SECRET" to SECRET_VALUE,
      "LOGFLARE_API_KEY" to "logflare-key",
    ))
    assert(layered.secretsJsonKeys == listOf("LOGFLARE_API_KEY", "SHOPIFY_APP_CLIENT_SECRET"))
    assert(layered.overriddenSecretsJsonKeys.isEmpty())
  }

  @Test
  fun `the variable itself is not passed on`() {
    val layered = layerSecretsJson(mapOf(SECRETS_JSON_VARIABLE to """{"A":"b"}"""))
    assert(SECRETS_JSON_VARIABLE !in layered.variables)
  }

  @Test
  fun `an empty object reports no keys rather than an absent variable`() {
    val layered = layerSecretsJson(mapOf(SECRETS_JSON_VARIABLE to "{}"))
    assert(layered.secretsJsonKeys == emptyList<String>())
  }

  @Test
  fun `every other source wins over the JSON, and the overlap is named`() {
    val json = """{"PORT":"1234","MONOLITH_BASE_URL":"https://stale.example.org","DSS_TO_MONOLITH_API_KEY":"key"}"""
    val env = mapOf(
      "PORT" to "9999",
      "MONOLITH_BASE_URL" to "https://monolith.example.org",
      SECRETS_JSON_VARIABLE to json,
    )
    val layered = layerSecretsJson(env)
    assert(layered.variables["PORT"] == "9999")
    assert(layered.variables["MONOLITH_BASE_URL"] == "https://monolith.example.org")
    assert(layered.variables["DSS_TO_MONOLITH_API_KEY"] == "key")
    assert(layered.overriddenSecretsJsonKeys == listOf("MONOLITH_BASE_URL", "PORT"))
  }

  @Test
  fun `a JSON entry reaches Config like a real variable`() {
    val shopLinkKey = "k".repeat(32)
    val json = """{"LOGFLARE_API_KEY":"logflare-key","LOGFLARE_SOURCE_NAME":"dropnext.dss","SHOPIFY_SHOP_LINK_KEY":"$shopLinkKey"}"""
    val env = mapOf(
      "SHOPIFY_APP_CLIENT_ID" to "good-id",
      "SHOPIFY_APP_CLIENT_SECRET" to "good-secret",
      "DSS_BASE_URL" to "https://dss.example.org",
      "MONOLITH_BASE_URL" to "https://monolith.example.org",
      "MONOLITH_TO_DSS_API_KEY" to "x".repeat(32),
      "DSS_TO_MONOLITH_API_KEY" to "dss-to-monolith-secret",
      SECRETS_JSON_VARIABLE to json,
    )
    val config = Config.from(layerSecretsJson(env).variables)
    assert(config.logflareEnabled)
    assert(config.shopLinkKey?.value == shopLinkKey)
  }

  @Test
  fun `a required key missing everywhere still fails the boot by name`() {
    val json = """{"SHOPIFY_APP_CLIENT_ID":"good-id"}"""
    val variables = layerSecretsJson(mapOf(SECRETS_JSON_VARIABLE to json)).variables
    val failure = runCatching { Config.from(variables) }.exceptionOrNull()
    assert(failure?.message == "Set env var SHOPIFY_APP_CLIENT_SECRET.")
  }

  @Test
  fun `invalid JSON fails without repeating the input`() {
    val message = failureMessageOf("""{"SHOPIFY_APP_CLIENT_SECRET":"$SECRET_VALUE""")
    assert(message == "$SECRETS_JSON_VARIABLE is not valid JSON.")
    assert(SECRET_VALUE !in message)
  }

  @Test
  fun `a top level that is not an object fails`() {
    val message = failureMessageOf("""["$SECRET_VALUE"]""")
    assert(message == "$SECRETS_JSON_VARIABLE must hold a JSON object.")
  }

  @Test
  fun `a value that is not a string fails naming the key and not the value`() {
    val message = failureMessageOf("""{"SHOPIFY_APP_CLIENT_ID":"id","PORT":9999}""")
    assert(message == "$SECRETS_JSON_VARIABLE must hold a string for key PORT.")
    assert("9999" !in message)
  }

  @Test
  fun `null and nested values are not strings either`() {
    assert("for key A." in failureMessageOf("""{"A":null}"""))
    assert("for key B." in failureMessageOf("""{"B":{"C":"$SECRET_VALUE"}}"""))
  }
}
