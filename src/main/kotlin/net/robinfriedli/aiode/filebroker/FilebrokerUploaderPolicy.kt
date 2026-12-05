package net.robinfriedli.aiode.filebroker

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.robinfriedli.filebroker.FilebrokerApi
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Keep the FQL uploader filter and the redirect protection policy consistent. */
object FilebrokerUploaderPolicy {
    @JvmStatic
    fun isPreferredUploader(api: FilebrokerApi, uploaderPk: Long): Boolean =
        uploaderPk == 1L || uploaderPk == api.currentLogin?.user?.pk

    @JvmStatic
    fun preferredUploaderFilter(api: FilebrokerApi): String {
        val userPk = api.currentLogin?.user?.pk
        return if (userPk == null || userPk == 1L) "(@uploader = 1)"
        else "(@uploader = $userPk OR @uploader = 1)"
    }

    @JvmStatic
    @Throws(InterruptedException::class, ExecutionException::class, TimeoutException::class)
    fun findPreferredPost(api: FilebrokerApi, postPk: Long): FilebrokerApi.PostDetailed? {
        return try {
            val post = api.getPostAsync(postPk).get(10, TimeUnit.SECONDS)
            post.takeIf { isPreferredUploader(api, it.create_user.pk) }
        } catch (e: ExecutionException) {
            val response = e.cause as? FilebrokerApi.InvalidHttpResponseException
            val inaccessible = response?.status == 403 && runCatching {
                Json.parseToJsonElement(response?.body.orEmpty()).jsonObject["error_code"]?.jsonPrimitive?.intOrNull == 403_001
            }.getOrDefault(false)
            if (response?.status == 404 || inaccessible) null else throw e
        }
    }

    @JvmStatic
    @Throws(InterruptedException::class, ExecutionException::class, TimeoutException::class)
    fun isProtectedMapping(api: FilebrokerApi, postPk: Long): Boolean = findPreferredPost(api, postPk) != null
}
