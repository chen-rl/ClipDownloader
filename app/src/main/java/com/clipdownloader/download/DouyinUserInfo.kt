package com.clipdownloader.download

import com.clipdownloader.util.LogFile
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 抖音博主资料：按 sec_uid 读当前昵称和抖音号。
 *
 * 走 iesdouyin 的公开资料接口 `web/api/v2/user/info/`——免登录、免签名，带一枚 UA 就能调
 * （2026-12-24 实测，主机与安卓设备上都通）。之所以单独查它：作品列表接口返回的作者对象里
 * **没有抖音号**（`unique_id` 在登录态下也是空的），而抖音号是博主唯一能自己改的标识，
 * 只有拿到它才能发现「博主改号了」。实测博主改抖音号后 sec_uid、uid 都不变，变的只有抖音号和昵称。
 *
 * 顺带能判断账号还在不在：账号不存在（注销 / 封禁）时接口返回 `status_code=5`。
 */
class DouyinUserInfo {

    data class Info(
        val nickname: String,
        /** 当前抖音号；极少数账号没有抖音号时为空串 */
        val handle: String,
        val secUid: String,
    )

    sealed class Result {
        data class Found(val info: Info) : Result()

        /** 账号不存在（注销 / 封禁）：接口返回 status_code=5 / 2 */
        object NotFound : Result()

        /** 没查到（网络异常、被风控、返回格式变了）。调用方只能当作「这次不知道」，不能当成任何变化 */
        data class Unavailable(val reason: String) : Result()
    }

    fun fetch(secUid: String): Result {
        val id = secUid.trim()
        if (id.isEmpty()) return Result.Unavailable("没有 sec_uid")
        return try {
            client.newCall(
                Request.Builder()
                    .url("https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=$id")
                    .header("User-Agent", UA)
                    .build()
            ).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) return Result.Unavailable("HTTP ${resp.code}")
                parse(body)
            }
        } catch (e: Exception) {
            LogFile.w(TAG, "查博主资料失败: ${e.javaClass.simpleName}: ${e.message}")
            Result.Unavailable(e.javaClass.simpleName)
        }
    }

    private fun parse(body: String): Result {
        val json = try {
            JSONObject(body)
        } catch (_: Exception) {
            return Result.Unavailable("返回的不是 JSON")
        }
        return when (val status = json.optInt("status_code", -1)) {
            0 -> {
                val u = json.optJSONObject("user_info")
                if (u == null) Result.Unavailable("没有 user_info")
                else Result.Found(
                    Info(
                        nickname = u.optString("nickname"),
                        handle = u.optString("unique_id"),
                        secUid = u.optString("sec_uid"),
                    )
                )
            }
            5, 2 -> Result.NotFound
            else -> Result.Unavailable("status_code=$status")
        }
    }

    companion object {
        private const val TAG = "DouyinUserInfo"

        private const val UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 " +
                "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"

        private val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
