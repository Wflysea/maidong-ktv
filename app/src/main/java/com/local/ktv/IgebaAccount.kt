package com.local.ktv

import android.os.Build
import org.json.JSONObject
import java.io.IOException
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

/** Own-account authentication; optional credentials share the encrypted session vault. */
internal object IgebaAccount {
    data class Session(val userId: Long, val nickname: String)
    @Volatile var session: Session? = null
        private set
    private var cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private val registrationCookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private var generation = 0
    private data class Credentials(val account: String, val password: String)
    private var credentials: Credentials? = null
    private val reloginLock = Any()
    private var lastReloginAttempt = 0L
    val automaticLoginEnabled: Boolean get() = synchronized(this) { credentials != null }
    private var codeSentAt = 0L
    private var codePhone = ""
    private const val REGISTER_URL = "http://gc.amanktv.cn/usr.php"
    internal const val LOGIN_MAX_ATTEMPTS = 3

    /** 纯判定：HTTP 状态是否值得重试（限流和服务端错误）。 */
    internal fun shouldRetryStatus(status: Int): Boolean = status == 429 || status in 500..599

    private var vault: IgebaSessionVault? = null

    @Synchronized fun initialize(context: android.content.Context) {
        if (vault != null) return
        val storage = IgebaSessionVault(context)
        vault = storage
        runCatching {
            val saved = storage.load() ?: return@runCatching
            val restored = Session(saved.getLong("userId"), saved.getString("nickname"))
            require(restored.userId > 0)
            val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
            val entries = saved.getJSONArray("cookies")
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val expires = item.optLong("expires", -1)
                if (expires >= 0 && expires <= System.currentTimeMillis()) continue
                val uri = URI(item.getString("uri"))
                if (uri.host != "app.ige8.net") continue
                val cookie = java.net.HttpCookie(item.getString("name"), item.getString("value")).apply {
                    domain = item.optString("domain").takeIf { it.isNotEmpty() }
                    path = item.optString("path", "/")
                    secure = item.optBoolean("secure")
                    version = item.optInt("version")
                    if (expires >= 0) maxAge = ((expires - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                }
                jar.cookieStore.add(uri, cookie)
            }
            credentials = saved.optJSONObject("credentials")?.let {
                Credentials(it.getString("account"), it.getString("password"))
            }
            cookies = jar
            session = restored
        }.onFailure {
            storage.clear()
            android.util.Log.w("IgebaAccount", "保存的账号会话无法恢复，请重新登录")
        }
    }

    private fun persist(value: Session, jar: CookieManager, savedCredentials: Credentials? = credentials) {
        val entries = org.json.JSONArray()
        for (uri in jar.cookieStore.urIs) {
            if (uri.host != "app.ige8.net") continue
            for (cookie in jar.cookieStore.get(uri)) {
                if (cookie.hasExpired()) continue
                entries.put(JSONObject().put("uri", uri.toString()).put("name", cookie.name)
                    .put("value", cookie.value).put("domain", cookie.domain.orEmpty())
                    .put("path", cookie.path ?: "/").put("secure", cookie.secure).put("version", cookie.version)
                    .put("expires", if (cookie.maxAge < 0) -1L else System.currentTimeMillis() + cookie.maxAge.coerceAtMost(315360000L) * 1000))
            }
        }
        val saved = JSONObject().put("userId", value.userId).put("nickname", value.nickname).put("cookies", entries)
        savedCredentials?.let { saved.put("credentials", JSONObject().put("account", it.account).put("password", it.password)) }
        vault?.save(saved)
    }

    @Synchronized fun logout() {
        generation++
        session = null
        credentials = null
        cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        vault?.clear()
    }

    @Synchronized fun attach(connection: HttpURLConnection) {
        cookies.get(connection.url.toURI(), emptyMap()).forEach { (key, values) ->
            if (key.equals("Cookie", true)) connection.setRequestProperty(key, values.joinToString("; "))
        }
    }

    @Synchronized fun receive(connection: HttpURLConnection) {
        cookies.put(connection.url.toURI(), connection.headerFields.filterKeys { it != null })
        if (connection.headerFields.keys.any { it.equals("Set-Cookie", true) }) {
            session?.let { value -> runCatching { persist(value, cookies) }
                .onFailure { android.util.Log.w("IgebaAccount", "账号会话更新未能保存") } }
        }
    }

    /** 一条连接候选：目标 URL + 是否用域名 Host（IP 直连时需要）。 */
    private data class Endpoint(val url: String, val host: String?)

    /**
     * 候选地址：域名优先；若电视 DNS 解析异常，回退到已知 IP 直连。
     * IP 直连必须显式携带 Host 头，否则服务端虚拟主机匹配不到。
     */
    private fun loginEndpoints(url: String): List<Endpoint> {
        if (!url.equals(IgebaApiClient.ADDRESS_URL, ignoreCase = true)) return listOf(Endpoint(url, null))
        return listOf(
            Endpoint(url, null),
            Endpoint("http://47.103.101.98/telnet.php", "app.ige8.net"),
        )
    }

    private fun request(url: String, version: String, command: String, params: JSONObject,
                        jar: CookieManager = registrationCookies): JSONObject {
        val form = linkedMapOf("VER" to version, "CMD" to command, "PARAMS" to params.toString())
        val body = form.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }.toByteArray(Charsets.UTF_8)
        val endpoints = loginEndpoints(url)
        var lastError: Throwable? = null
        val diagnostics = StringBuilder()
        // 每条候选地址各尝试若干次；域名超时后立刻切 IP 直连，避免死等。
        for (endpoint in endpoints) {
            val target = URL(endpoint.url)
            repeat(LOGIN_MAX_ATTEMPTS) { attempt ->
                val connection = target.openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 25_000
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    connection.setRequestProperty("User-Agent", IgebaApiClient.USER_AGENT)
                    endpoint.host?.let { connection.setRequestProperty("Host", it) }
                    jar.get(target.toURI(), emptyMap()).forEach { (key, values) ->
                        if (key.equals("Cookie", true)) connection.setRequestProperty(key, values.joinToString("; "))
                    }
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.outputStream.use { it.write(body) }
                    val status = connection.responseCode
                    if (status !in 200..299) {
                        lastError = IOException("账号服务 HTTP $status")
                        diagnostics.append("${target.host}:HTTP$status; ")
                        if (shouldRetryStatus(status) && attempt < LOGIN_MAX_ATTEMPTS - 1) {
                            Thread.sleep(400L * (attempt + 1))
                            return@repeat
                        }
                        throw lastError!!
                    }
                    jar.put(target.toURI(), connection.headerFields.filterKeys { it != null })
                    return JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                } catch (error: Throwable) {
                    if (error is IOException || error is java.net.SocketTimeoutException) {
                        lastError = error
                        val kind = when (error) {
                            is java.net.SocketTimeoutException -> "超时"
                            is java.net.ConnectException -> "拒绝"
                            is java.net.UnknownHostException -> "DNS失败"
                            else -> "网络异常"
                        }
                        if (diagnostics.length < 120) diagnostics.append("${target.host}:$kind; ")
                        if (attempt < LOGIN_MAX_ATTEMPTS - 1) {
                            Thread.sleep(400L * (attempt + 1))
                            return@repeat
                        }
                    } else throw error
                } finally {
                    connection.disconnect()
                }
            }
        }
        throw IOException("连接i歌霸失败[${diagnostics.toString().trimEnd(';', ' ')}]，请检查电视网络或换手机热点")
    }

    fun login(account: String, password: String, remember: Boolean = false): Session {
        require(account.isNotBlank() && password.isNotEmpty()) { "请输入账号和密码" }
        val epoch = synchronized(this) { ++generation }
        val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        val value = authenticate(account, password, jar)
        val savedCredentials = if (remember) Credentials(account.trim(), password) else null
        synchronized(this) {
            check(epoch == generation) { "本次登录已取消" }
            persist(value, jar, savedCredentials)
            session = value
            cookies = jar
            credentials = savedCredentials
        }
        return value
    }

    /**
     * 手机扫码代登录：手机端已跨域向 i歌霸完成 DO_LOGIN 并拿到 UserKey/UserId，
     * 这里直接导入会话，电视无需再连 app.ige8.net（电视网络常连不上该主机）。
     * 取址接口不依赖 Cookie，账号权益由 UserId 决定，因此空 Cookie jar 即可。
     */
    @Synchronized fun loginWithImportedKey(userId: Long, nickname: String, userKey: String): Session {
        val value = parseImportedCredential(userId, nickname, userKey)
        val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        generation++
        persist(value, jar, null)
        session = value
        cookies = jar
        credentials = null
        return value
    }

    /** 纯校验：手机端下发的登录凭据是否可用于导入会话。 */
    internal fun parseImportedCredential(userId: Long, nickname: String, userKey: String): Session {
        require(userId > 0) { "账号编号无效" }
        require(userKey.isNotBlank()) { "缺少 UserKey，请重新扫码登录" }
        return Session(userId, nickname.ifBlank { "i歌霸用户" })
    }

    private fun authenticate(account: String, password: String, jar: CookieManager): Session {
        val params = JSONObject().put("UserName", account.trim()).put("Password", password)
            .put("ExeInfos", JSONObject().put("MaidongKTV", BuildConfig.VERSION_NAME).toString())
            .put("EnvInfos", JSONObject().put("Os", "Android ${Build.VERSION.RELEASE}").toString())
            .put("PlayerInfos", JSONObject().toString()).put("ReferId", 0)
        val result = request(IgebaApiClient.ADDRESS_URL, "10.0", "DO_LOGIN", params, jar)
        return parseSession(result)
    }

    /** One recovery at a time; failed requests retain the previous session. */
    fun relogin(expected: Session): Session = synchronized(reloginLock) recovery@ {
        val saved: Credentials
        val epoch: Int
        synchronized(this) {
            val current = session ?: throw IOException("账号已退出，请重新登录")
            check(current.userId == expected.userId) { "账号已切换，请重试下载" }
            if (current !== expected) return@recovery current
            saved = credentials ?: throw IOException("会话已失效，请重新登录并勾选自动恢复登录")
            val now = System.nanoTime()
            check(lastReloginAttempt == 0L || now - lastReloginAttempt >= 60_000_000_000L) {
                "账号恢复请求过于频繁，请稍后重试"
            }
            lastReloginAttempt = now
            epoch = generation
        }
        val jar = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        val value = authenticate(saved.account, saved.password, jar)
        check(value.userId == expected.userId) { "恢复登录返回的账号不一致" }
        synchronized(this) {
            check(epoch == generation && session === expected) { "账号已变更，本次恢复已取消" }
            persist(value, jar)
            cookies = jar
            session = value
            generation++
        }
        value
    }

    internal fun parseSession(result: JSONObject): Session {
        if (result.optInt("Code", -1) <= 0) throw IOException(result.optString("Reason", "登录失败").take(160))
        val user = result.optJSONObject("UserInfo") ?: throw IOException("登录响应缺少用户信息")
        val id = user.optLong("UserId", 0)
        if (id <= 0) throw IOException("登录响应缺少有效账号编号")
        return Session(id, user.optString("NickName", "i歌霸用户"))
    }

    @Synchronized fun remainingSeconds(phone: String): Long =
        if (codePhone == phone) ((codeSentAt + 120_000L - android.os.SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0) else 0

    fun sendCode(phone: String) {
        require(phone.matches(Regex("1[3-9]\\d{9}"))) { "请输入有效的中国大陆手机号" }
        synchronized(this) {
            val left = remainingSeconds(phone)
            check(left == 0L) { "请在 ${left} 秒后重新获取验证码" }
            codePhone = phone
            codeSentAt = android.os.SystemClock.elapsedRealtime()
        }
        val result = request(REGISTER_URL, "1", "SND_VERIFY",
            JSONObject().put("Addr", phone).put("VerifyType", 1).put("SignName", "i歌霸"))
        if (result.optInt("Result", -1) < 0) throw IOException(result.optString("Description", "验证码发送失败").take(160))
    }

    fun register(phone: String, password: String, code: String) {
        require(phone.matches(Regex("1[3-9]\\d{9}"))) { "请输入有效的中国大陆手机号" }
        require(password.isNotEmpty() && code.isNotBlank()) { "请输入密码和验证码" }
        val result = request(REGISTER_URL, "1", "DO_REG", JSONObject()
            .put("AccountName", phone).put("Email", "").put("Mobile", phone)
            .put("Password", password).put("VerifyBy", 4).put("VerifyCode", code.trim()))
        if (result.optInt("Result", -1) < 0) throw IOException(result.optString("Description", "注册失败").take(160))
    }
}
