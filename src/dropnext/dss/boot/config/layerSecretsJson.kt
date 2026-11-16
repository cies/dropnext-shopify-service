package dropnext.dss.boot.config

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive


/**
 * In AWS, ECS injects the whole Secrets Manager secret as this one variable,
 * so the list of secret keys is the one [Config.from] reads, not a second one in the infra.
 */
const val SECRETS_JSON_VARIABLE = "DROPNEXT_SECRETS_JSON"

/**
 * The variables [Config.from] reads, and which of them came from [SECRETS_JSON_VARIABLE] (names only, sorted).
 *
 * Not a data class: a generated `toString` would print every secret.
 */
class LayeredEnv(
  val variables: Map<String, String>,
  /** `null` when [SECRETS_JSON_VARIABLE] is absent or blank, which is every local run. */
  val secretsJsonKeys: List<String>?,
  val overriddenSecretsJsonKeys: List<String>,
)

/**
 * [env] over the entries of its [SECRETS_JSON_VARIABLE], which sit directly above the built-in defaults.
 * Every other source wins:
 * plain configuration is reviewed in git, and a stale copy left in the secret must not override it.
 *
 * The variable itself is dropped from the result, so nothing downstream can print it.
 */
fun layerSecretsJson(env: Map<String, String>): LayeredEnv {
  val variables = env - SECRETS_JSON_VARIABLE
  val raw = env[SECRETS_JSON_VARIABLE]
  if (raw.isNullOrBlank()) {
    return LayeredEnv(variables, secretsJsonKeys = null, overriddenSecretsJsonKeys = emptyList())
  }

  val secrets = parseSecretsJson(raw)
  return LayeredEnv(
    variables = secrets + variables,
    secretsJsonKeys = secrets.keys.sorted(),
    overriddenSecretsJsonKeys = secrets.keys.filter { it in variables }.sorted(),
  )
}

/** Every failure names at most a key: the values are the secrets. */
private fun parseSecretsJson(raw: String): Map<String, String> {
  // The parser's message quotes the input around the error.
  // It is therefore neither repeated nor kept as the cause, which a stack trace would print.
  val element =
    try {
      Json.parseToJsonElement(raw)
    } catch (_: SerializationException) {
      error("$SECRETS_JSON_VARIABLE is not valid JSON.")
    }
  val entries = element as? JsonObject
    ?: error("$SECRETS_JSON_VARIABLE must hold a JSON object.")
  return entries.mapValues { (key, value) ->
    val primitive = value as? JsonPrimitive
    if (primitive == null || !primitive.isString) {
      error("$SECRETS_JSON_VARIABLE must hold a string for key $key.")
    }
    primitive.content
  }
}
