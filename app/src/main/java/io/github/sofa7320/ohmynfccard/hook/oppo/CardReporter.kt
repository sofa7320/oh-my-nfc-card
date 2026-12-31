package io.github.sofa7320.ohmynfccard.hook.oppo

import android.view.View
import io.github.sofa7320.ohmynfccard.data.CardBalance
import io.github.sofa7320.ohmynfccard.hook.CardIdentity
import io.github.sofa7320.ohmynfccard.hook.HLog
import io.github.sofa7320.ohmynfccard.hook.Wallets
import io.github.sofa7320.ohmynfccard.hook.oppo.bridge.OppoBridge
import org.json.JSONArray
import org.json.JSONObject

// ===== 身份查找 =====

internal fun HookState.lookupIdentity(view: View?, url: String): CardIdentity? {
    // RecyclerView 会复用视图，优先按 URL 查找
    val norm = normalizeUrl(url)
    // 共享 URL 下视图可能被 RecyclerView 复用成另一张卡，viewToIdentity 同样不可信，直接放弃认卡
    if (url in ambiguousUrls || (norm != null && norm in ambiguousUrls)) return null
    val byUrl = (if (norm != null) urlToIdentity[norm] else null) ?: urlToIdentity[url]
    if (byUrl != null) {
        if (view != null) viewToIdentity[view] = byUrl
        return byUrl
    }
    return if (view != null) viewToIdentity[view] else null
}

// ===== 卡片记录与上报 =====

/**
 * 过滤占位卡。银行卡/信用卡记录可能在推导出卡号/AID 之前合法地上报
 * identity=-1（见 identityOf），所以仅有 -1/0 不再足以丢弃一张卡——否则部分 OPPO 机型上
 * 银行卡会消失。
 */
internal fun isPlaceholderCard(identity: CardIdentity, faceUrl: String?, name: String): Boolean {
    val label = name.ifBlank { identity.name }.trim()
    if (label.contains("添加")) return true
    val id = identity.id.trim()
    val idPlaceholder = id.isEmpty() || id == "-1" || id == "0"
    if (!idPlaceholder) return false
    if (identity.type == "transit") return true
    return faceUrl.isNullOrBlank() && label.length <= 2
}

/** 判断名称是否只是身份占位 */
internal fun isPlaceholderCardName(name: String?, identity: CardIdentity): Boolean {
    val value = name?.trim().orEmpty()
    if (value.isEmpty()) return true
    return value == identity.id.trim() || value == identity.fileKey.trim()
}

/** 新名称是占位时保留已有的有效名称 */
internal fun resolveCardName(existingName: String?, incomingName: String?, identity: CardIdentity): String {
    val incoming = incomingName?.trim().orEmpty()
    val existing = existingName?.trim().orEmpty()
    return when {
        !isPlaceholderCardName(incoming, identity) -> incoming
        !isPlaceholderCardName(existing, identity) -> existing
        incoming.isNotEmpty() -> incoming
        else -> existing.ifEmpty { identity.name.trim().ifEmpty { identity.id } }
    }
}

/**
 * 判断两张卡是否允许按同卡面 URL 合并。
 * 仅用于把非 AID 占位别名并入真实 AID 记录（恰好一方为 AID）；双方都是 AID 时
 * 属于共用默认封面的独立实体卡，双方都不是 AID 时无法判断谁是权威，均不合并。
 */
internal fun canDedupeByFaceUrl(existingIdentity: String, incomingIdentity: String): Boolean {
    if (existingIdentity.trim() == incomingIdentity.trim()) return false
    return isAidIdentity(existingIdentity) != isAidIdentity(incomingIdentity)
}

internal fun HookState.recordCard(identity: CardIdentity, faceUrl: String?, name: String = "", balance: CardBalance? = null) {
    // 只有主进程可以上报卡片
    // 子进程上报会把名称翻回默认值，并把本地自定义路径换回远程默认地址
    if (!isMainProcess) return
    if (isPlaceholderCard(identity, faceUrl, name)) {
        skipPlaceholder.incrementAndGet()
        return
    }
    // 同一张实体卡不能以两个类型族同时出现
    for ((k, v) in detected) {
        if (v.optString("identity") == identity.id && v.optString("type") != identity.type) {
            detected.remove(k)
            OppoBridge.oplog(
                "oppo", "dedupe-type",
                "keep=${identity.type} drop=${v.optString("type")} card=${HLog.maskKey(identity.fileKey)}",
            )
        }
    }
    if (pairCount.get() == 0L) pairCount.incrementAndGet()
    val key = Wallets.configKey(walletPackage, identity.fileKey)
    val normUrl = dedupeUrl(faceUrl)
    val existingName = detected[key]?.optString("name", "")
    val normName = resolveCardName(existingName, name.ifBlank { identity.name }, identity)
    var duplicateKey: String? = null
    var duplicate: JSONObject? = null
    if (normUrl != null) {
        for ((k, v) in detected) {
            if (k == key) continue
            if (v.optString("type") != identity.type) continue
            if (!canDedupeByFaceUrl(v.optString("identity"), identity.id)) continue
            val otherUrl = dedupeUrl(v.optString("faceUrl", ""))
            if (otherUrl != null && otherUrl == normUrl) {
                duplicateKey = k
                duplicate = v
                break
            }
        }
    }
    if (duplicate != null && duplicateKey != null) {
        val oldIdentity = duplicate.optString("identity")
        val keepNew = isAidIdentity(identity.id) && !isAidIdentity(oldIdentity)
        if (keepNew) {
            detected.remove(duplicateKey)
            OppoBridge.oplog(
                "oppo",
                "dedupe",
                "keep=${HLog.maskKey(identity.fileKey)} drop=${HLog.maskKey("${identity.type}:$oldIdentity")}",
            )
        } else {
            // 合并到优先保留 AID 的记录，并更新它当前的卡面/名称/余额
            try {
                duplicate.put("lastSeen", System.currentTimeMillis())
                val mergedName = resolveCardName(duplicate.optString("name", ""), name, identity)
                if (mergedName.isNotBlank()) duplicate.put("name", mergedName)
                if (faceUrl != null) duplicate.put("faceUrl", faceUrl)
                if (balance != null) duplicate.put("balance", balance.toJson())
                detected[duplicateKey] = duplicate
                cardsSnapshotReady = true
            } catch (_: Throwable) {
            }
            OppoBridge.oplog(
                "oppo",
                "dedupe",
                "keep=${HLog.maskKey("${identity.type}:$oldIdentity")} drop=${HLog.maskKey(identity.fileKey)}",
            )
            reportIfDue()
            return
        }
    }
    try {
        val o = JSONObject()
            .put("type", identity.type)
            .put("identity", identity.id)
            .put("name", normName)
            .put("subtitle", "")
            .put("lastSeen", System.currentTimeMillis())
            .put("appElementIds", JSONArray())
            .put("wallet", walletPackage)
            .put("walletKind", Wallets.kindOf(walletPackage))
            .put("walletLabel", Wallets.labelOf(walletPackage))
        if (balance != null) o.put("balance", balance.toJson())
        if (faceUrl != null) o.put("faceUrl", faceUrl) else o.put("faceUrl", JSONObject.NULL)
        detected[key] = o
        cardsSnapshotReady = true
        reportIfDue()
    } catch (_: Throwable) {
    }
}

internal fun isAidIdentity(id: String): Boolean {
    val v = id.trim().uppercase()
    if (v.length < 10) return false
    if (v.startsWith("A0000006")) return true
    return v.firstOrNull()?.isLetter() == true && v.count { it.isDigit() } >= 6
}

internal fun HookState.reportIfDue() {
    val now = System.currentTimeMillis()
    val last = lastReportAt.get()
    if (now - last < 10_000L) return
    if (!lastReportAt.compareAndSet(last, now)) return
    if (detected.isEmpty()) return
    try {
        sendAllDetected()
    } catch (_: Throwable) {
    }
}

/** 发送完整的已识别卡片快照 */
internal fun HookState.sendAllDetected() {
    if (!isMainProcess) return
    if (!cardsSnapshotReady) return
    val arr = JSONArray()
    for (o in detected.values) arr.put(o)
    val json = arr.toString()
    // 保留逐张 CARD 帧兼容旧版面板
    OppoBridge.sendCards(json)
    // 发送带替换语义的全量快照 CARDS_FULL
    OppoBridge.sendCardsFull(json)
    sentCardKeys.addAll(detected.keys)
    reportedCards.set(sentCardKeys.size.toLong())
    lastHookReportAt = System.currentTimeMillis()
    sendHeartbeat("hook-report")
}

/**
 * 钱包卡包执行移除操作后，从已识别集合中剔除对应卡片
 *
 * 钱包只在前端隐藏/删除服务端条目，不再调用的模型 getter 不会自动清理内存记录
 */
internal fun HookState.removeDetectedByIdentity(identityId: String, name: String? = null) {
    val bizId = identityId.trim()
    if (bizId.isEmpty()) return
    var hit = 0
    for ((key, value) in detected) {
        if (value.optString("identity") != bizId) continue
        if (detected.remove(key) != null) {
            hit++
            sentCardKeys.remove(key)
            val type = value.optString("type")
            if (type.isNotEmpty()) {
                localCustomFace.remove("$type:$bizId")
                aidType.remove(bizId)
                forgetAuthoritativeName(authoritativeNames, bizId)
            }
        }
    }
    OppoBridge.oplog(
        "oppo",
        if (hit > 0) "card-removed" else "card-remove-miss",
        "biz=${HLog.maskKey("x:$bizId")} hit=$hit nameLen=${name?.length ?: 0}",
    )
    if (hit == 0) return
    cardsSnapshotReady = true
    lastReportAt.set(System.currentTimeMillis())
    sendAllDetected()
}

/** 重置节流并立即推送全部卡片 */
internal fun HookState.pushAllNow() {
    try {
        lastReportAt.set(0L)
        sendAllDetected()
    } catch (_: Throwable) {
    }
}

/** 给桥接 REQ_CARDS 拉取协议的完整已识别卡片快照 */
internal fun HookState.buildCardsJson(): String {
    return try {
        val arr = JSONArray()
        for (o in detected.values) arr.put(o)
        arr.toString()
    } catch (_: Throwable) {
        "[]"
    }
}
