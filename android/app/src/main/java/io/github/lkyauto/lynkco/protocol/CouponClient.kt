package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

class CouponClient(
    private val apiClient: LynkCoApiClient,
    private val sleepFn: suspend (Long) -> Unit = { delay(it) }
) {

    suspend fun getCouponTypes(): ApiJsonResponse {
        return apiClient.requestSignedPost(
            path = EP_COUPON_TYPE_LIST,
            bodyBytes = EMPTY_JSON_BYTES,
            extraHeaders = COUPON_EXTRA_HEADERS,
            includeTokenInNativeHeaders = true
        )
    }

    suspend fun getCouponList(
        couponTypeId: String,
        pageNo: Int = 1,
        pageSize: Int = PAGE_SIZE,
        sortType: Int = 1,
        nextCursor: String = ""
    ): ApiJsonResponse {
        val params = linkedMapOf<String, String?>(
            "sortType" to sortType.toString(),
            "couponType" to couponTypeId,
            "pageNo" to pageNo.toString(),
            "pageSize" to pageSize.toString(),
            "backgroundUrlVersion" to "2"
        )
        if (pageNo > 1 && nextCursor.isNotBlank()) {
            params["nextCursor"] = nextCursor
        }
        return apiClient.requestSignedPost(
            path = EP_COUPON_LIST,
            query = params,
            bodyBytes = EMPTY_JSON_BYTES,
            extraHeaders = COUPON_EXTRA_HEADERS,
            includeTokenInNativeHeaders = true
        )
    }

    suspend fun getCouponDetail(couponId: String): ApiJsonResponse {
        val params = linkedMapOf<String, String?>(
            "couponId" to couponId,
            "backgroundUrlVersion" to "2"
        )
        return apiClient.requestSignedPost(
            path = EP_COUPON_DETAIL,
            query = params,
            bodyBytes = EMPTY_JSON_BYTES,
            extraHeaders = COUPON_EXTRA_HEADERS,
            includeTokenInNativeHeaders = true
        )
    }

    suspend fun receiveCoupon(couponId: String, couponCode: String): ApiJsonResponse {
        val params = linkedMapOf<String, String?>(
            "couponId" to couponId,
            "couponCode" to couponCode
        )
        return apiClient.requestSignedPost(
            path = EP_COUPON_RECEIVE,
            query = params,
            bodyBytes = EMPTY_JSON_BYTES,
            extraHeaders = COUPON_EXTRA_HEADERS,
            includeTokenInNativeHeaders = true
        )
    }

    suspend fun scanAndClaimAftersaleCoupons(
        dryRun: Boolean = false,
        targetCategories: Set<String> = setOf(DEFAULT_CATEGORY_NAME),
        currentState: AftersaleCouponState = AftersaleCouponState(),
        retryIneligible: Boolean = false,
        claimIntervalMs: Long = DEFAULT_CLAIM_INTERVAL_MS,
        maxClaims: Int = MAX_CLAIMS_PER_RUN,
        nowSec: Long = System.currentTimeMillis() / 1000L,
        nowIso: String = OffsetDateTime.now().toString()
    ): CouponScanResult {
        val wanted = targetCategories.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val updatedSeen = currentState.seenIds.toMutableMap()

        val typesResp = getCouponTypes()
        if (typesResp.isGatewayError()) {
            return CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = "failed",
                errorKind = "gateway_error",
                errorMessage = SecretMasker.redact(typesResp.message.ifBlank { "HTTP ${typesResp.httpStatus}" }),
                checkedAtIso = nowIso,
                updatedState = pruneCouponState(currentState, updatedSeen, emptyList())
            )
        }
        if (!isCouponApiOk(typesResp)) {
            val authErr = isCouponAuthError(typesResp)
            val riskErr = !authErr && isCouponRiskOrCaptcha(typesResp)
            val errKind = when {
                authErr -> "auth_invalid"
                riskErr -> "risk_stopped"
                else -> "api_error"
            }
            val (_, msg) = extractCodeAndMsg(typesResp.json)
            val code = typesResp.codeStr
            return CouponScanResult(
                ok = false,
                dryRun = dryRun,
                status = if (riskErr) "risk_stopped" else if (authErr) "auth_invalid" else "failed",
                riskStopped = riskErr,
                authError = authErr,
                errorKind = errKind,
                errorMessage = SecretMasker.redact(msg.ifBlank { code.ifBlank { "获取领券分类失败" } }),
                checkedAtIso = nowIso,
                updatedState = pruneCouponState(currentState, updatedSeen, emptyList())
            )
        }

        val matchedCats = mutableListOf<CouponCategorySummary>()
        val rawCats = typesResp.dataElement as? JsonArray
        if (rawCats != null) {
            for (el in rawCats) {
                val cat = el as? JsonObject ?: continue
                val isDeleted = safeInt(cat["isDelete"]) ?: 0
                if (isDeleted == 1) continue
                val cname = strVal(cat["categoryName"])
                if (cname !in wanted) continue
                val catId = strVal(cat["id"])
                if (catId.isEmpty()) continue
                val cCount = safeInt(cat["couponCount"]) ?: 0
                matchedCats += CouponCategorySummary(
                    id = catId,
                    categoryName = cname,
                    couponCount = cCount
                )
            }
        }

        val evaluatedItems = mutableListOf<CouponCandidateInfo>()
        val claimable = mutableListOf<CouponCandidateInfo>()
        val seenItemIds = hashSetOf<String>()

        var totalCount = 0
        var claimableCount = 0
        var alreadyClaimedCount = 0
        var ineligibleCachedCount = 0
        var skippedPaidCount = 0
        var unavailableCount = 0

        for (cat in matchedCats) {
            if (cat.couponCount <= 0) continue
            var nextCursor = ""
            for (pageNo in 1..MAX_COUPON_PAGES) {
                val listResp = getCouponList(
                    couponTypeId = cat.id,
                    pageNo = pageNo,
                    pageSize = PAGE_SIZE,
                    sortType = 1,
                    nextCursor = nextCursor
                )
                if (listResp.isGatewayError()) {
                    return CouponScanResult(
                        ok = false,
                        dryRun = dryRun,
                        status = "failed",
                        categories = matchedCats,
                        items = evaluatedItems,
                        claimable = claimable,
                        counts = CouponCountsSummary(
                            total = totalCount,
                            claimableFree = claimableCount,
                            alreadyClaimed = alreadyClaimedCount,
                            ineligibleCached = ineligibleCachedCount,
                            skippedPaid = skippedPaidCount,
                            unavailable = unavailableCount
                        ),
                        errorKind = "gateway_error",
                        errorMessage = SecretMasker.redact(listResp.message.ifBlank { "HTTP ${listResp.httpStatus}" }),
                        checkedAtIso = nowIso,
                        updatedState = pruneCouponState(currentState, updatedSeen, emptyList())
                    )
                }
                if (!isCouponApiOk(listResp)) {
                    val authErr = isCouponAuthError(listResp)
                    val riskErr = !authErr && isCouponRiskOrCaptcha(listResp)
                    val errKind = when {
                        authErr -> "auth_invalid"
                        riskErr -> "risk_stopped"
                        else -> "api_error"
                    }
                    val (code, msg) = extractCodeAndMsg(listResp.json)
                    return CouponScanResult(
                        ok = false,
                        dryRun = dryRun,
                        status = if (riskErr) "risk_stopped" else if (authErr) "auth_invalid" else "failed",
                        categories = matchedCats,
                        items = evaluatedItems,
                        claimable = claimable,
                        counts = CouponCountsSummary(
                            total = totalCount,
                            claimableFree = claimableCount,
                            alreadyClaimed = alreadyClaimedCount,
                            ineligibleCached = ineligibleCachedCount,
                            skippedPaid = skippedPaidCount,
                            unavailable = unavailableCount
                        ),
                        riskStopped = riskErr,
                        authError = authErr,
                        errorKind = errKind,
                        errorMessage = SecretMasker.redact(msg.ifBlank { code.ifBlank { "获取售后券列表失败" } }),
                        checkedAtIso = nowIso,
                        updatedState = pruneCouponState(currentState, updatedSeen, emptyList())
                    )
                }

                val dataObj = listResp.dataElement as? JsonObject ?: break
                val displaySwitch = (dataObj["displayModelSwitch"] as? JsonPrimitive)?.booleanOrNull
                val pageItems = dataObj["data"] as? JsonArray
                if (pageItems == null || pageItems.isEmpty()) break

                for (rawEl in pageItems) {
                    val rawItem = rawEl as? JsonObject ?: continue
                    val candidate = evaluateCouponItem(
                        item = rawItem,
                        displayModelSwitch = displaySwitch,
                        seenIds = updatedSeen,
                        retryIneligible = retryIneligible,
                        nowSec = nowSec,
                        categoryName = cat.categoryName
                    )
                    if (candidate.id.isNotEmpty() && !seenItemIds.add(candidate.id)) {
                        continue
                    }
                    evaluatedItems += candidate
                    totalCount++
                    when (candidate.decision) {
                        CouponDecision.CLAIMABLE_FREE -> {
                            claimableCount++
                            claimable += candidate
                        }
                        CouponDecision.ALREADY_CLAIMED -> alreadyClaimedCount++
                        CouponDecision.INELIGIBLE_CACHED -> ineligibleCachedCount++
                        CouponDecision.SKIPPED_PAID -> skippedPaidCount++
                        CouponDecision.UNAVAILABLE -> unavailableCount++
                    }
                }

                val totalNum = safeInt(dataObj["total"])
                nextCursor = strVal(dataObj["nextCursor"])
                if (totalNum != null && pageNo * PAGE_SIZE >= totalNum) {
                    break
                }
                if (pageItems.size < PAGE_SIZE && nextCursor.isEmpty()) {
                    break
                }
            }
        }

        val counts = CouponCountsSummary(
            total = totalCount,
            claimableFree = claimableCount,
            alreadyClaimed = alreadyClaimedCount,
            ineligibleCached = ineligibleCachedCount,
            skippedPaid = skippedPaidCount,
            unavailable = unavailableCount
        )

        if (dryRun || claimable.isEmpty()) {
            val status = if (dryRun) {
                if (claimable.isNotEmpty()) "claimable" else "no_new"
            } else {
                "no_new"
            }
            return CouponScanResult(
                ok = true,
                dryRun = dryRun,
                status = status,
                categories = matchedCats,
                items = evaluatedItems,
                claimable = claimable,
                counts = counts,
                checkedAtIso = nowIso,
                updatedState = pruneCouponState(currentState, updatedSeen, emptyList())
            )
        }

        val claimed = mutableListOf<CouponClaimRecord>()
        val alreadyOnSubmit = mutableListOf<CouponClaimRecord>()
        val ineligible = mutableListOf<CouponClaimRecord>()
        val unavailable = mutableListOf<CouponClaimRecord>()
        val failed = mutableListOf<CouponClaimRecord>()
        var writeCalls = 0
        var riskStopped = false
        var authError = false
        var errorKind = ""
        var errorMessage = ""
        var overallOk = true

        val limit = maxClaims.coerceAtLeast(0)
        val interval = claimIntervalMs.coerceAtLeast(0L)
        for ((idx, coupon) in claimable.take(limit).withIndex()) {
            if (idx > 0 && interval > 0L) {
                sleepFn(interval)
            }
            writeCalls++
            val resp = receiveCoupon(coupon.id, coupon.couponCode)
            if (resp.isGatewayError()) {
                overallOk = false
                errorKind = "gateway_error"
                errorMessage = SecretMasker.redact(resp.message.ifBlank { "HTTP ${resp.httpStatus}" })
                failed += CouponClaimRecord(
                    id = coupon.id,
                    couponCode = coupon.couponCode,
                    name = coupon.name,
                    value = coupon.value,
                    validity = coupon.validity,
                    claimedAtIso = nowIso,
                    status = "failed",
                    message = errorMessage
                )
                break
            }
            val (code, msg) = extractCodeAndMsg(resp.json)
            val safeMsg = SecretMasker.redact(msg.ifBlank { code })

            if (isCouponApiOk(resp)) {
                val rec = CouponClaimRecord(
                    id = coupon.id,
                    couponCode = coupon.couponCode,
                    name = coupon.name,
                    value = coupon.value,
                    validity = coupon.validity,
                    claimedAtIso = nowIso,
                    status = "claimed",
                    message = safeMsg
                )
                claimed += rec
                updatedSeen[coupon.id] = CouponSeenRecord(
                    status = "claimed",
                    tsSec = nowSec,
                    name = coupon.name,
                    value = coupon.value
                )
                continue
            }

            val failureKind = classifyReceiveFailure(resp)
            when (failureKind) {
                "auth_invalid" -> {
                    overallOk = false
                    authError = true
                    errorKind = "auth_invalid"
                    errorMessage = safeMsg.ifBlank { "领券时登录态已失效" }
                    break
                }
                "risk_stopped" -> {
                    riskStopped = true
                    errorKind = "risk_stopped"
                    errorMessage = safeMsg.ifBlank { "触发风控或验证码拦截，已立即中止领取" }
                    failed += CouponClaimRecord(
                        id = coupon.id,
                        couponCode = coupon.couponCode,
                        name = coupon.name,
                        value = coupon.value,
                        validity = coupon.validity,
                        claimedAtIso = nowIso,
                        status = "risk_stopped",
                        message = errorMessage
                    )
                    break
                }
                "already_claimed" -> {
                    alreadyOnSubmit += CouponClaimRecord(
                        id = coupon.id,
                        couponCode = coupon.couponCode,
                        name = coupon.name,
                        value = coupon.value,
                        validity = coupon.validity,
                        claimedAtIso = nowIso,
                        status = "already_claimed",
                        message = safeMsg
                    )
                    updatedSeen[coupon.id] = CouponSeenRecord(
                        status = "claimed",
                        tsSec = nowSec,
                        name = coupon.name,
                        value = coupon.value
                    )
                }
                "ineligible" -> {
                    ineligible += CouponClaimRecord(
                        id = coupon.id,
                        couponCode = coupon.couponCode,
                        name = coupon.name,
                        value = coupon.value,
                        validity = coupon.validity,
                        claimedAtIso = nowIso,
                        status = "ineligible",
                        message = safeMsg
                    )
                    updatedSeen[coupon.id] = CouponSeenRecord(
                        status = "ineligible",
                        tsSec = nowSec,
                        name = coupon.name,
                        value = coupon.value
                    )
                }
                "unavailable" -> {
                    unavailable += CouponClaimRecord(
                        id = coupon.id,
                        couponCode = coupon.couponCode,
                        name = coupon.name,
                        value = coupon.value,
                        validity = coupon.validity,
                        claimedAtIso = nowIso,
                        status = "unavailable",
                        message = safeMsg
                    )
                }
                else -> {
                    failed += CouponClaimRecord(
                        id = coupon.id,
                        couponCode = coupon.couponCode,
                        name = coupon.name,
                        value = coupon.value,
                        validity = coupon.validity,
                        claimedAtIso = nowIso,
                        status = "failed",
                        message = safeMsg
                    )
                }
            }
        }

        val finalStatus = when {
            authError -> "auth_invalid"
            errorKind == "gateway_error" -> "failed"
            claimed.isNotEmpty() -> "claimed"
            riskStopped -> "risk_stopped"
            failed.isNotEmpty() -> "failed"
            else -> "no_new"
        }

        return CouponScanResult(
            ok = overallOk,
            dryRun = false,
            status = finalStatus,
            categories = matchedCats,
            items = evaluatedItems,
            claimable = claimable,
            counts = counts,
            claimed = claimed,
            alreadyClaimedOnSubmit = alreadyOnSubmit,
            ineligible = ineligible,
            unavailable = unavailable,
            failed = failed,
            writeCalls = writeCalls,
            riskStopped = riskStopped,
            authError = authError,
            errorKind = errorKind,
            errorMessage = errorMessage,
            checkedAtIso = nowIso,
            updatedState = pruneCouponState(currentState, updatedSeen, claimed)
        )
    }

    companion object {
        const val EP_COUPON_TYPE_LIST = "/app/coupon/type/list"
        const val EP_COUPON_LIST = "/app/coupon/list"
        const val EP_COUPON_DETAIL = "/app/coupon/detail"
        const val EP_COUPON_RECEIVE = "/app/coupon/receive"

        const val DEFAULT_CATEGORY_NAME = "售后服务"
        const val MAX_COUPON_PAGES = 10
        const val PAGE_SIZE = 20
        const val MAX_CLAIMS_PER_RUN = 20
        const val DEFAULT_CLAIM_INTERVAL_MS = 1_500L
        const val INELIGIBLE_CACHE_TTL_SEC = 30L * 86400L
        const val MAX_SEEN_IDS = 200
        const val MAX_LAST_CLAIMED = 10

        private val EMPTY_JSON_BYTES = "{}".toByteArray(Charsets.UTF_8)

        val COUPON_EXTRA_HEADERS: Map<String, String> = mapOf(
            "ca_version" to "1",
            "x-requiretoken" to "false",
            "acl-app" to "BUYER",
            "Origin" to "https://app.lynkco.com",
            "Referer" to "https://app.lynkco.com/"
        )

        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy/MM/dd").withZone(LynkCoClock.CHINA_ZONE)

        private val AUTH_CODES = setOf(
            "user-not-login",
            "user-login-invalid-expired",
            "401",
            "10001",
            "10002",
            "40001",
            "token_invalid",
            "token_expired",
            "unauthorized",
            "auth_invalid",
            "invalid_token",
            "not_login",
            "session_expired",
            "kick_out",
            "relogin"
        )

        private val AUTH_KEYWORDS = listOf(
            "user-not-login",
            "user-login-invalid-expired",
            "未登录",
            "登录状态失效",
            "登录失效",
            "重新登录",
            "token无效",
            "token失效",
            "token过期",
            "unauthorized",
            "token expired",
            "invalid token",
            "not login"
        )

        private val RISK_CODES = setOf(
            "need.validate.check",
            "account.exist.risk.error",
            "user.account.risk.control.interception",
            "share.need.validate.check"
        )

        private val RISK_KEYWORDS = listOf(
            "need.validate.check",
            "account.exist.risk.error",
            "risk.control",
            "captcha",
            "geetest",
            "验证码",
            "风控",
            "风险",
            "拦截",
            "操作频繁",
            "安全验证"
        )

        private val PAID_BUTTON_KEYWORDS = listOf("积分", "兑换", "元购", "购买", "支付")

        private val ALREADY_CLAIMED_KEYWORDS = listOf(
            "已领",
            "领取过",
            "已达上限",
            "超出限领",
            "超过限领",
            "达到领取上限",
            "限领",
            "已拥有",
            "不可重复",
            "重复领取"
        )

        private val UNAVAILABLE_KEYWORDS = listOf(
            "抢光",
            "领完",
            "领光",
            "已结束",
            "未开始",
            "库存不足",
            "已下架",
            "不存在",
            "活动结束",
            "已过期"
        )

        private val INELIGIBLE_KEYWORDS = listOf(
            "不符合",
            "不满足",
            "白名单",
            "黑名单",
            "资格",
            "非车主",
            "仅限",
            "暂不支持",
            "无法领取",
            "无权",
            "车型不符",
            "等级不足",
            "认证"
        )

        fun pruneCouponState(
            prev: AftersaleCouponState,
            seenMap: Map<String, CouponSeenRecord>,
            newlyClaimed: List<CouponClaimRecord>,
            retryAfterEpochSec: Long? = null
        ): AftersaleCouponState {
            val prunedSeen = seenMap.entries
                .filter { it.key.isNotBlank() }
                .sortedByDescending { it.value.tsSec }
                .take(MAX_SEEN_IDS)
                .associate { it.key to it.value }
            val combinedLast = (newlyClaimed + prev.lastClaimedItems).take(MAX_LAST_CLAIMED)
            return AftersaleCouponState(
                seenIds = prunedSeen,
                totalClaimedCount = (prev.totalClaimedCount + newlyClaimed.size).coerceAtLeast(0),
                lastClaimedItems = combinedLast,
                retryAfterEpochSec = retryAfterEpochSec
            )
        }

        fun extractCodeAndMsg(obj: JsonObject): Pair<String, String> {
            val code = strVal(obj["code"] ?: obj["errCode"] ?: obj["errorCode"])
            val msg = strVal(obj["message"] ?: obj["msg"] ?: obj["errMsg"] ?: obj["error"])
            return code to msg
        }

        fun isCouponApiOk(resp: ApiJsonResponse): Boolean {
            if (resp.httpStatus !in 200..299) return false
            return isCouponApiOk(resp.json)
        }

        fun isCouponApiOk(obj: JsonObject): Boolean {
            val success = (obj["success"] as? JsonPrimitive)?.booleanOrNull == true
            if (success) return true
            val (code, _) = extractCodeAndMsg(obj)
            return code.lowercase() in setOf("success", "200", "0")
        }

        fun isCouponAuthError(resp: ApiJsonResponse): Boolean {
            if (resp.hasGatewayHeaderError()) return false
            if (resp.httpStatus == 401) return true
            if (resp.httpStatus == 403 && !resp.isGatewayError()) return true
            return isCouponAuthError(resp.json)
        }

        fun isCouponAuthError(obj: JsonObject): Boolean {
            if (isCouponApiOk(obj)) return false
            val (code, msg) = extractCodeAndMsg(obj)
            val codeLower = code.lowercase()
            if (codeLower in AUTH_CODES) return true
            val msgLower = msg.lowercase()
            return AUTH_KEYWORDS.any { msgLower.contains(it) || codeLower.contains(it) }
        }

        fun isCouponRiskOrCaptcha(resp: ApiJsonResponse): Boolean = isCouponRiskOrCaptcha(resp.json)

        fun isCouponRiskOrCaptcha(obj: JsonObject): Boolean {
            if (isCouponApiOk(obj)) return false
            val (code, msg) = extractCodeAndMsg(obj)
            val codeLower = code.lowercase()
            if (codeLower in RISK_CODES) return true
            val combined = "$codeLower ${msg.lowercase()}"
            return RISK_KEYWORDS.any { combined.contains(it) }
        }

        fun classifyReceiveFailure(resp: ApiJsonResponse): String {
            if (isCouponAuthError(resp)) return "auth_invalid"
            if (isCouponRiskOrCaptcha(resp)) return "risk_stopped"
            val (code, msg) = extractCodeAndMsg(resp.json)
            val combined = "$code $msg".lowercase()
            if (ALREADY_CLAIMED_KEYWORDS.any { combined.contains(it) }) return "already_claimed"
            if (UNAVAILABLE_KEYWORDS.any { combined.contains(it) }) return "unavailable"
            if (INELIGIBLE_KEYWORDS.any { combined.contains(it) }) return "ineligible"
            return "failed"
        }

        fun formatCouponValidity(item: JsonObject): String {
            val effDay = safeInt(item["effectiveDay"]) ?: 0
            if (effDay > 0) {
                return "领取${effDay}天内有效"
            }
            val startMs = safeLong(item["validStartAt"]) ?: 0L
            val endMs = safeLong(item["validEndAt"]) ?: 0L
            if (endMs > 0L) {
                val endStr = DATE_FORMATTER.format(Instant.ofEpochMilli(endMs))
                if (startMs > 0L) {
                    val startStr = DATE_FORMATTER.format(Instant.ofEpochMilli(startMs))
                    return "$startStr-$endStr"
                }
                return "至 $endStr"
            }
            return "长期有效"
        }

        fun evaluateCouponItem(
            item: JsonObject,
            displayModelSwitch: Boolean? = null,
            seenIds: Map<String, CouponSeenRecord> = emptyMap(),
            allowRepeat: Boolean = false,
            retryIneligible: Boolean = false,
            nowSec: Long = System.currentTimeMillis() / 1000L,
            categoryName: String = DEFAULT_CATEGORY_NAME
        ): CouponCandidateInfo {
            val couponId = strVal(item["id"])
            val couponCode = strVal(item["couponCode"])
            val name = strVal(item["couponProductName"] ?: item["couponName"]).ifEmpty { "未命名服务券" }
            val valueDesc = strVal(item["showInterestsDesc"])
            val validity = formatCouponValidity(item)

            val statusM = item["couponStatusModel"] as? JsonObject
            val displayM = item["couponDisplayModel"] as? JsonObject

            val buttonText = strVal(displayM?.get("buttonText"))
            val getTypeEl = item["couponGetType"]
            val integralNum = safeInt(item["integralNumber"]) ?: 0
            val realReceFlag = (item["realReceFlag"] as? JsonPrimitive)?.booleanOrNull
            val alreadyReceCount = safeInt(item["alreadyReceCount"]) ?: 0
            val flagAlreadyGet = (statusM?.get("flagOfAlreadyGet") as? JsonPrimitive)?.booleanOrNull == true
            val flagOfGet = (statusM?.get("flagOfGet") as? JsonPrimitive)?.booleanOrNull
            val statusOfGet = safeInt(statusM?.get("statusOfGet"))
            val countOfGet = safeInt(statusM?.get("countOfGet")) ?: 0
            val buttonType = safeInt(displayM?.get("buttonType"))
            val buttonEnabled = (displayM?.get("buttonEnabled") as? JsonPrimitive)?.booleanOrNull
            val badgeType = safeInt(displayM?.get("badgeType")) ?: 0
            val displayStatus = safeInt(displayM?.get("displayStatus"))
            val remainCount = safeInt(displayM?.get("remainCount")) ?: countOfGet

            fun finish(decision: CouponDecision, reason: String): CouponCandidateInfo = CouponCandidateInfo(
                id = couponId,
                couponCode = couponCode,
                name = name,
                value = valueDesc,
                validity = validity,
                categoryName = categoryName,
                decision = decision,
                reason = reason,
                buttonText = buttonText,
                remainCount = remainCount
            )

            // 1. 严格仅领免费券（绝不触碰积分兑换/付费券）
            val getTypeOk = isFreeCouponGetType(getTypeEl)
            val buttonLooksPaid = PAID_BUTTON_KEYWORDS.any { buttonText.contains(it) }
            if (!getTypeOk || integralNum > 0 || buttonLooksPaid) {
                return finish(CouponDecision.SKIPPED_PAID, "需积分兑换或非免费券，已安全跳过")
            }

            // 2. 已领防重与 30 天无资格冷却
            if (!allowRepeat) {
                if (flagAlreadyGet || alreadyReceCount > 0 || buttonText == "再次领取") {
                    return finish(CouponDecision.ALREADY_CLAIMED, "账号已领取过该券")
                }
                val rec = seenIds[couponId]
                if (rec != null) {
                    if (rec.status == "claimed") {
                        return finish(CouponDecision.ALREADY_CLAIMED, "本地记录已领取")
                    }
                    if (rec.status == "ineligible" && !retryIneligible && (nowSec - rec.tsSec) < INELIGIBLE_CACHE_TTL_SEC) {
                        return finish(CouponDecision.INELIGIBLE_CACHED, "此前返回不符合领取条件（缓存期内跳过）")
                    }
                }
            }

            // 3. 基本可领字段检查
            if (couponId.isEmpty() || couponCode.isEmpty()) {
                return finish(CouponDecision.UNAVAILABLE, "缺少卡券 id 或 couponCode")
            }
            if (realReceFlag == false) {
                return finish(CouponDecision.UNAVAILABLE, "realReceFlag 为 false，当前不可领")
            }

            // 4. 优先基于 couponDisplayModel（新版展示模型）判定
            val useDisplayModel = (displayM != null && displayM.isNotEmpty()) && (displayModelSwitch != false)
            if (useDisplayModel) {
                if (badgeType == 2 || buttonType == 2) {
                    return finish(CouponDecision.ALREADY_CLAIMED, "已领取")
                }
                if (badgeType == 1) {
                    return finish(CouponDecision.UNAVAILABLE, "已抢光")
                }
                if (badgeType == 3) {
                    return finish(CouponDecision.UNAVAILABLE, "活动已结束")
                }
                if (displayStatus == 1) {
                    return finish(CouponDecision.UNAVAILABLE, "尚未开始领取")
                }
                if (displayStatus == 3) {
                    return finish(CouponDecision.UNAVAILABLE, "活动已结束")
                }
                if (displayStatus == 4) {
                    return finish(CouponDecision.UNAVAILABLE, "已抢光")
                }
                val rawRemain = safeInt(displayM?.get("remainCount"))
                if (buttonType == 1 && buttonEnabled == true) {
                    if (rawRemain != null && rawRemain < 1) {
                        return finish(CouponDecision.UNAVAILABLE, "剩余库存为 0")
                    }
                    return finish(CouponDecision.CLAIMABLE_FREE, "免费可领取")
                }
                return finish(CouponDecision.UNAVAILABLE, buttonText.ifEmpty { "当前状态不可领取" })
            }

            // 5. 回退兼容旧版 couponStatusModel
            if (statusOfGet == 1) {
                return finish(CouponDecision.UNAVAILABLE, "尚未开始领取")
            }
            if (statusOfGet == 3) {
                return finish(CouponDecision.UNAVAILABLE, "活动已结束")
            }
            if (statusOfGet == 2) {
                if (countOfGet < 1) {
                    return finish(CouponDecision.UNAVAILABLE, "剩余库存为 0")
                }
                if (flagOfGet == true) {
                    return finish(CouponDecision.CLAIMABLE_FREE, "免费可领取")
                }
                return finish(CouponDecision.UNAVAILABLE, "当前账号不可领取")
            }

            return finish(CouponDecision.UNAVAILABLE, "无法确认领取状态")
        }

        private fun isFreeCouponGetType(el: JsonElement?): Boolean {
            if (el == null || el is JsonNull) return true
            val prim = el as? JsonPrimitive ?: return false
            if (prim.booleanOrNull != null) return false
            val text = prim.contentOrNull?.trim().orEmpty()
            return text.isEmpty() || text == "1"
        }

        private fun strVal(el: JsonElement?): String {
            if (el == null || el is JsonNull) return ""
            val prim = el as? JsonPrimitive ?: return ""
            if (prim.booleanOrNull != null) return ""
            return prim.contentOrNull?.trim().orEmpty()
        }

        private fun safeInt(el: JsonElement?): Int? {
            if (el == null || el is JsonNull) return null
            val prim = el as? JsonPrimitive ?: return null
            if (prim.booleanOrNull != null) return null
            prim.intOrNull?.let { return it }
            prim.doubleOrNull?.let { return it.toInt() }
            val text = prim.contentOrNull?.trim().orEmpty()
            if (text.isEmpty()) return null
            return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
        }

        private fun safeLong(el: JsonElement?): Long? {
            if (el == null || el is JsonNull) return null
            val prim = el as? JsonPrimitive ?: return null
            if (prim.booleanOrNull != null) return null
            prim.longOrNull?.let { return it }
            prim.doubleOrNull?.let { return it.toLong() }
            val text = prim.contentOrNull?.trim().orEmpty()
            if (text.isEmpty()) return null
            return text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
        }
    }
}
