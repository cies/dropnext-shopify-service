package dropnext.dss.testutil.helper

import dropnext.dss.contract.ApiError
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse


/**
 * The `error` field of the contract's own [ApiError].
 * Substring-matching the raw body would keep passing if the envelope changed shape, which is exactly the break the
 * monolith would feel.
 */
internal suspend fun HttpResponse.errorMessage(): String = body<ApiError>().error
