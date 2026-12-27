package io.github.lkyauto.lynkco.protocol

import io.github.lkyauto.lynkco.state.LynkCoClock
import io.github.lkyauto.lynkco.state.SecretMasker
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

class Layer1VehicleClient(
    private val apiClient: LynkCoApiClient,
    private val nativeBaseUrl: String = GatewaySigner.NATIVE_BASE_URL,
    private val baseUrl: String = GatewaySigner.BASE_URL,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val nowIso: () -> String = { OffsetDateTime.now().toString() }
) {
    // 1..8 Core Phase 1 Direct Endpoints
    suspend fun getUserInfo(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_USER_INFO,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = nativeBaseUrl
        )

    suspend fun getMemberInfo(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_MEMBER_INFO,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getEnergyExpire(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_ENERGY_EXPIRE,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getAccountCounts(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_ALL_COUNT,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun checkCarOwner(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_CHECK_CAR_OWNER,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getAftersaleVehicleFiles(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_AFTERSALE_VEHICLE_FILE,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getVehicleFile(vin: String): ApiJsonResponse {
        val cleaned = vin.trim()
        require(cleaned.isNotEmpty()) { "vin 不能为空" }
        return apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_VEHICLE_FILE,
            query = mapOf("vin" to cleaned),
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )
    }

    suspend fun getSimCertRecords(): ApiJsonResponse =
        apiClient.requestSignedGet(
            path = LynkCoApiClient.EP_SIM_CERT_RECORD,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    // 9..14 Extended Phase 1 Direct Endpoints (with 405 GET/POST fallback)
    suspend fun getSimCertRecordDetail(vin: String = ""): ApiJsonResponse {
        val cleaned = vin.trim()
        val query = if (cleaned.isNotEmpty()) mapOf("vin" to cleaned) else null
        return apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_SIM_CERT_RECORD_DETAIL,
            preferredMethod = "GET",
            query = query,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )
    }

    suspend fun getMallMessages(pageNum: Int = 1, pageSize: Int = 20): ApiJsonResponse {
        val pn = pageNum.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        val query = linkedMapOf(
            "pageNum" to pn.toString(),
            "pageSize" to ps.toString()
        )
        val body = """{"pageNum":$pn,"pageSize":$ps}""".toByteArray(Charsets.UTF_8)
        return apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_MALL_MESSAGE_PAGING,
            preferredMethod = "GET",
            query = query,
            bodyBytes = body,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )
    }

    suspend fun getMallMessageUnreadCount(): ApiJsonResponse =
        apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_MALL_MESSAGE_UNREAD_COUNT,
            preferredMethod = "GET",
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getMemberBirthdayReminder(): ApiJsonResponse =
        apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_MEMBER_BIRTHDAY_REMINDER,
            preferredMethod = "GET",
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )

    suspend fun getOrderDealerList(pageNum: Int = 1, pageSize: Int = 20): ApiJsonResponse {
        val pn = pageNum.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        val query = linkedMapOf(
            "pageNum" to pn.toString(),
            "pageSize" to ps.toString()
        )
        val body = """{"pageNum":$pn,"pageSize":$ps}""".toByteArray(Charsets.UTF_8)
        return apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_ORDER_DEALER_LIST,
            preferredMethod = "GET",
            query = query,
            bodyBytes = body,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )
    }

    suspend fun getHchargerRecords(pageNum: Int = 1, pageSize: Int = 20): ApiJsonResponse {
        val pn = pageNum.coerceAtLeast(1)
        val ps = pageSize.coerceAtLeast(1)
        val body = """{"pageNum":$pn,"pageSize":$ps,"current":$pn,"size":$ps}""".toByteArray(Charsets.UTF_8)
        val query = linkedMapOf(
            "pageNum" to pn.toString(),
            "pageSize" to ps.toString(),
            "current" to pn.toString(),
            "size" to ps.toString()
        )
        return apiClient.requestSignedFlexible(
            path = LynkCoApiClient.EP_HCHARGER_MY_RECORDS,
            preferredMethod = "POST",
            query = query,
            bodyBytes = body,
            includeTokenInNativeHeaders = true,
            targetBaseUrl = baseUrl
        )
    }

    suspend fun fetchSnapshot(
        includeExtended: Boolean = true,
        onAuthFailureRefresh: (suspend () -> String?)? = null
    ): VehicleSnapshot {
        val checkedAt = nowIso()
        val endpointStatuses = linkedMapOf<String, EndpointCallStatus>()
        var authErrorMsg = ""

        suspend fun safeDirect(
            key: String,
            allowAuthRefresh: Boolean = false,
            call: suspend () -> ApiJsonResponse
        ): JsonElement? {
            val t0 = nowMillis()
            var resp: ApiJsonResponse
            try {
                resp = call()
            } catch (auth: ProtocolAuthExpiredException) {
                if (allowAuthRefresh && onAuthFailureRefresh != null) {
                    val refreshedTok = runCatching { onAuthFailureRefresh() }.getOrNull()
                    if (!refreshedTok.isNullOrBlank()) {
                        apiClient.setToken(refreshedTok)
                        return safeDirect(key, allowAuthRefresh = false, call = call)
                    }
                }
                val ms = (nowMillis() - t0).coerceAtLeast(0L)
                val msg = SecretMasker.redact(auth.message ?: "领克登录态已失效").take(180)
                if (authErrorMsg.isEmpty()) authErrorMsg = msg
                endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = true, ms = ms, error = msg)
                return null
            } catch (e: Throwable) {
                val ms = (nowMillis() - t0).coerceAtLeast(0L)
                val msg = SecretMasker.redact(e.message ?: e.toString()).take(180)
                endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = false, ms = ms, error = msg)
                return null
            }

            if (resp.looksLikeAuthFailure() && allowAuthRefresh && onAuthFailureRefresh != null) {
                val refreshedTok = runCatching { onAuthFailureRefresh() }.getOrNull()
                if (!refreshedTok.isNullOrBlank()) {
                    apiClient.setToken(refreshedTok)
                    val t1 = nowMillis()
                    resp = try {
                        call()
                    } catch (e: Throwable) {
                        val ms = (nowMillis() - t1).coerceAtLeast(0L)
                        val msg = SecretMasker.redact(e.message ?: e.toString()).take(180)
                        if (e is ProtocolAuthExpiredException) {
                            if (authErrorMsg.isEmpty()) authErrorMsg = msg
                            endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = true, ms = ms, error = msg)
                        } else {
                            endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = false, ms = ms, error = msg)
                        }
                        return null
                    }
                }
            }

            val ms = (nowMillis() - t0).coerceAtLeast(0L)
            if (resp.looksLikeAuthFailure()) {
                val errTxt = SecretMasker.redact(resp.message.ifBlank { "领克登录态已失效" }).take(180)
                if (authErrorMsg.isEmpty()) authErrorMsg = errTxt
                endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = true, ms = ms, error = errTxt)
                return null
            }
            if (!LynkCoApiClient.isApiOk(resp)) {
                val errTxt = SecretMasker.redact(resp.message.ifBlank { resp.codeStr.ifBlank { "业务返回非成功" } }).take(160)
                endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = false, ms = ms, error = errTxt)
                return null
            }
            endpointStatuses[key] = EndpointCallStatus(ok = true, authInvalid = false, ms = ms)
            return resp.dataElement
        }

        suspend fun safeExtendedDirect(key: String, call: suspend () -> ApiJsonResponse): JsonElement? {
            val t0 = nowMillis()
            val resp = try {
                call()
            } catch (e: Throwable) {
                val ms = (nowMillis() - t0).coerceAtLeast(0L)
                endpointStatuses[key] = EndpointCallStatus(
                    ok = false,
                    authInvalid = false,
                    ms = ms,
                    error = SecretMasker.redact(e.message ?: e.toString()).take(160)
                )
                return null
            }
            val ms = (nowMillis() - t0).coerceAtLeast(0L)
            if (!LynkCoApiClient.isApiOk(resp)) {
                val errTxt = SecretMasker.redact(resp.message.ifBlank { resp.codeStr.ifBlank { "业务返回非成功" } }).take(160)
                endpointStatuses[key] = EndpointCallStatus(ok = false, authInvalid = false, ms = ms, error = errTxt)
                return null
            }
            endpointStatuses[key] = EndpointCallStatus(ok = true, authInvalid = false, ms = ms)
            return resp.dataElement
        }

        fun authAbort(): VehicleSnapshot = VehicleSnapshot(
            ok = false,
            checkedAtIso = checkedAt,
            errorKind = "auth_invalid",
            errorMessage = authErrorMsg.ifBlank { "领克登录态已失效" },
            endpointStatuses = endpointStatuses
        )

        // #1 Probe user_info first with 1-time refresh retry
        val userInfo = safeDirect("user_info", allowAuthRefresh = true) { getUserInfo() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        // #2..#6 Core endpoints
        val memberInfo = safeDirect("member_info") { getMemberInfo() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        val energyExpire = safeDirect("energy_expire") { getEnergyExpire() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        val allCount = safeDirect("all_count") { getAccountCounts() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        val isOwnerEl = safeDirect("car_owner") { checkCarOwner() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        val aftersaleEl = safeDirect("aftersale_vehicle_file") { getAftersaleVehicleFiles() }
        if (authErrorMsg.isNotEmpty()) return authAbort()

        val aftersaleList = (aftersaleEl as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val detailByVin = linkedMapOf<String, JsonObject>()
        val vins = aftersaleList.mapNotNull { strVal(it["vin"]).takeIf { v -> v.isNotEmpty() } }
        var firstVin = vins.firstOrNull().orEmpty()

        // #7 Vehicle detail per VIN
        for (vin in vins) {
            val vfEl = safeDirect("vehicle_file") { getVehicleFile(vin) }
            if (authErrorMsg.isNotEmpty()) return authAbort()
            when (vfEl) {
                is JsonArray -> {
                    for (recEl in vfEl) {
                        val rec = recEl as? JsonObject ?: continue
                        val recVin = strVal(rec["vin"]).ifEmpty { vin }
                        detailByVin[recVin] = rec
                    }
                }
                is JsonObject -> detailByVin[vin] = vfEl
                else -> {}
            }
        }

        // #8 SIM cert record
        val simEl = safeDirect("sim_cert_record") { getSimCertRecords() }
        if (authErrorMsg.isNotEmpty()) return authAbort()
        val simByVin = linkedMapOf<String, JsonObject>()
        if (simEl is JsonArray) {
            for (recEl in simEl) {
                val rec = recEl as? JsonObject ?: continue
                val recVin = strVal(rec["vin"])
                if (recVin.isNotEmpty()) {
                    if (firstVin.isEmpty()) firstVin = recVin
                    simByVin[recVin] = rec
                }
            }
        }

        // #9..#14 Extended Direct Endpoints (isolated per-endpoint failures)
        val extendedDirect = linkedMapOf<String, JsonElement>()
        if (includeExtended) {
            safeExtendedDirect("sim_cert_record_detail") { getSimCertRecordDetail(firstVin) }
                ?.let { extendedDirect["sim_cert_detail"] = it }
            safeExtendedDirect("mall_message_paging") { getMallMessages() }
                ?.let { extendedDirect["mall_messages"] = it }
            safeExtendedDirect("mall_message_unread_count") { getMallMessageUnreadCount() }
                ?.let { extendedDirect["mall_unread_count"] = it }
            safeExtendedDirect("member_birthday_reminder") { getMemberBirthdayReminder() }
                ?.let { extendedDirect["birthday_reminder"] = it }
            safeExtendedDirect("order_dealer_list") { getOrderDealerList() }
                ?.let { extendedDirect["order_dealers"] = it }
            safeExtendedDirect("hcharger_records") { getHchargerRecords() }
                ?.let { extendedDirect["hcharger_records"] = it }
        }

        val profile = buildProfileInfo(
            userInfo = userInfo as? JsonObject,
            memberInfo = memberInfo as? JsonObject,
            energyExpire = energyExpire as? JsonObject,
            allCount = allCount as? JsonObject,
            isOwnerEl = isOwnerEl
        )
        val vehicles = buildVehicles(
            aftersaleList = aftersaleList,
            detailByVin = detailByVin,
            simByVin = simByVin
        )

        return VehicleSnapshot(
            ok = true,
            checkedAtIso = checkedAt,
            profile = profile,
            vehicles = vehicles,
            extendedDirect = extendedDirect,
            endpointStatuses = endpointStatuses
        )
    }

    companion object {
        private val TS_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(LynkCoClock.CHINA_ZONE)

        fun maskVin(vin: String): String {
            val s = vin.trim()
            if (s.isEmpty()) return ""
            if (s.length <= 8) return "*".repeat(s.length)
            return "${s.take(4)}${"*".repeat(maxOf(4, s.length - 8))}${s.takeLast(4)}"
        }

        fun maskPlate(plate: String): String {
            val s = plate.trim()
            if (s.isEmpty()) return ""
            if (s.length <= 3) return "${s.first()}${"*".repeat(s.length - 1)}"
            return "${s.take(2)}${"*".repeat(maxOf(3, s.length - 3))}${s.last()}"
        }

        private fun formatTs(el: JsonElement?): String {
            if (el == null || el is JsonNull) return ""
            val prim = el as? JsonPrimitive ?: return ""
            if (prim.booleanOrNull != null) return ""
            val rawNum = prim.longOrNull
            if (rawNum != null) {
                val sec = if (rawNum > 10_000_000_000L) rawNum / 1000L else rawNum
                return if (sec > 0L) TS_FORMATTER.format(Instant.ofEpochSecond(sec)) else ""
            }
            val text = prim.contentOrNull?.trim().orEmpty()
            if (text.length in setOf(10, 13) && text.all { it.isDigit() }) {
                val parsed = text.toLongOrNull() ?: return text
                val sec = if (parsed > 10_000_000_000L) parsed / 1000L else parsed
                return if (sec > 0L) TS_FORMATTER.format(Instant.ofEpochSecond(sec)) else ""
            }
            return text
        }

        private fun buildProfileInfo(
            userInfo: JsonObject?,
            memberInfo: JsonObject?,
            energyExpire: JsonObject?,
            allCount: JsonObject?,
            isOwnerEl: JsonElement?
        ): UserProfileInfo {
            val levelVo = memberInfo?.get("accountLevelVo") as? JsonObject
            val rawMedals = memberInfo?.get("hasMedals") as? JsonArray
            val medals = rawMedals?.mapNotNull { mEl ->
                val m = mEl as? JsonObject ?: return@mapNotNull null
                ProfileMedalItem(
                    name = strVal(m["medalName"]),
                    levelName = strVal(m["levelName"]),
                    expiredDate = strVal(m["expiredDate"]),
                    wearing = (intVal(m["wearFlag"]) ?: 0) == 1
                )
            }?.take(20).orEmpty()

            val commArr = memberInfo?.get("communityIdentify") as? JsonArray
            val commTags = commArr?.mapNotNull {
                strVal(it).takeIf { s -> s.isNotEmpty() }
            }?.take(10).orEmpty()

            val isOwner = (isOwnerEl as? JsonPrimitive)?.booleanOrNull

            return UserProfileInfo(
                displayName = strVal(userInfo?.get("displayName")),
                brandCode = strVal(userInfo?.get("brandCode")),
                channelName = strVal(userInfo?.get("channelName")),
                createdAt = formatTs(userInfo?.get("createdAt")),
                updatedAt = formatTs(userInfo?.get("updatedAt")),
                isCarOwner = isOwner,
                memberLevel = strVal(levelVo?.get("name")),
                memberLevelNum = intVal(levelVo?.get("num")),
                memberLevelExpireAt = formatTs(levelVo?.get("expiredAt")),
                memberGrowth = strVal(levelVo?.get("growth")),
                vehicleIdentify = strVal(memberInfo?.get("vehicleIdentify")),
                communityIdentify = commTags,
                medals = medals,
                counts = ProfileCountsInfo(
                    pointBalance = strVal(allCount?.get("pointBalance") ?: memberInfo?.get("point")),
                    growth = intVal(allCount?.get("growth")),
                    couponCount = intVal(allCount?.get("couponCount")),
                    medalCount = intVal(allCount?.get("medalCount")),
                    collectionCount = intVal(allCount?.get("collectionCount")),
                    focusCount = intVal(allCount?.get("focusCount")),
                    fansCount = intVal(allCount?.get("fansCount")),
                    publishCount = intVal(allCount?.get("publishCount"))
                ),
                expiringEnergy = ExpiringEnergyInfo(
                    point = intVal(energyExpire?.get("point")),
                    expiredDate = strVal(energyExpire?.get("expriedDate") ?: energyExpire?.get("expiredDate"))
                        .takeIf { it.isNotEmpty() }
                ),
                mobile = strVal(userInfo?.get("mobile") ?: memberInfo?.get("mobile")),
                email = strVal(userInfo?.get("email") ?: memberInfo?.get("email")),
                realName = strVal(memberInfo?.get("realName") ?: userInfo?.get("realName")),
                idCode = strVal(userInfo?.get("idCode") ?: memberInfo?.get("idCode")),
                loginIp = strVal(userInfo?.get("loginIp"))
            )
        }

        private fun buildVehicles(
            aftersaleList: List<JsonObject>,
            detailByVin: Map<String, JsonObject>,
            simByVin: Map<String, JsonObject>
        ): List<DirectVehicleInfo> {
            val orderedVins = linkedSetOf<String>()
            val aftersaleByVin = linkedMapOf<String, JsonObject>()
            for (item in aftersaleList) {
                val vin = strVal(item["vin"])
                if (vin.isNotEmpty()) {
                    aftersaleByVin[vin] = item
                    orderedVins.add(vin)
                }
            }
            for (vin in simByVin.keys) {
                if (vin.isNotEmpty()) {
                    orderedVins.add(vin)
                }
            }

            return orderedVins.map { vin ->
                val af = aftersaleByVin[vin]
                val dt = detailByVin[vin]
                val sim = simByVin[vin]
                val rawPlate = strVal(af?.get("plateNo") ?: dt?.get("plateNo") ?: sim?.get("plateNo"))
                val simCert = sim?.let {
                    SimCertInfo(
                        authStatus = strVal(it["authStatus"]),
                        authResult = strVal(it["authResult"]),
                        authDate = formatTs(it["authDate"]),
                        ownerType = strVal(it["ownerType"]),
                        categoryName = strVal(it["categoryName"])
                    )
                }
                val categoryPath = listOf(
                    strVal(dt?.get("firstCategoryName")),
                    strVal(dt?.get("secondCategoryName")),
                    strVal(dt?.get("thirdCategoryName"))
                ).filter { it.isNotEmpty() }.joinToString(" / ")

                DirectVehicleInfo(
                    vin = vin,
                    vinMasked = maskVin(vin),
                    plateNo = rawPlate,
                    plateMasked = maskPlate(rawPlate),
                    vehicleType = strVal(af?.get("vehicleType")),
                    vehicleTypeName = strVal(af?.get("vehicleTypeName") ?: sim?.get("vehicleName")),
                    saleVersionName = strVal(af?.get("saleVersionName")),
                    yearEditionName = strVal(af?.get("yearEditionName")),
                    engineName = strVal(af?.get("engineName")),
                    transmissionName = strVal(af?.get("transmissionName")),
                    steeringWheelPosition = strVal(af?.get("steeringWheelPositionName")),
                    marketName = strVal(af?.get("marketName")),
                    colorCode = strVal(dt?.get("colorCode")),
                    colorName = strVal(dt?.get("colorName") ?: sim?.get("colorName")),
                    appearanceName = strVal(dt?.get("appearanceName")),
                    itemName = strVal(dt?.get("itemName")),
                    pno18 = strVal(dt?.get("pno18")),
                    categoryPath = categoryPath,
                    skuImg = strVal(dt?.get("skuImg") ?: sim?.get("vehicleImageUrl")),
                    iccid = strVal(sim?.get("iccid") ?: dt?.get("iccid") ?: af?.get("iccid")),
                    imsi = strVal(sim?.get("imsi") ?: dt?.get("imsi") ?: af?.get("imsi")),
                    msisdn = strVal(sim?.get("msisdn") ?: dt?.get("msisdn") ?: af?.get("msisdn")),
                    tboxId = strVal(sim?.get("tboxId") ?: dt?.get("tboxId") ?: af?.get("tboxId")),
                    simCert = simCert
                )
            }
        }

        private fun strVal(el: JsonElement?): String {
            if (el == null || el is JsonNull) return ""
            val prim = el as? JsonPrimitive ?: return ""
            if (prim.booleanOrNull != null) return ""
            return prim.contentOrNull?.trim().orEmpty()
        }

        private fun intVal(el: JsonElement?): Int? {
            if (el == null || el is JsonNull) return null
            val prim = el as? JsonPrimitive ?: return null
            if (prim.booleanOrNull != null) return null
            return prim.intOrNull ?: prim.contentOrNull?.trim()?.toIntOrNull()
        }
    }
}
