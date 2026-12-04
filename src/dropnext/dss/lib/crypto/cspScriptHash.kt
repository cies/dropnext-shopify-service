package dropnext.dss.lib.crypto

import java.security.MessageDigest
import java.util.Base64


/** The `'sha256-…'` source a content security policy allows an inline [script] by, exactly as the page writes it. */
fun cspScriptHash(script: String): String {
  val digest = MessageDigest.getInstance("SHA-256").digest(script.toByteArray(Charsets.UTF_8))
  return "sha256-" + Base64.getEncoder().encodeToString(digest)
}
