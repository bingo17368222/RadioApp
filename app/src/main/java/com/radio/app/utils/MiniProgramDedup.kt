package com.radio.app.utils

import android.content.Context
import com.radio.app.database.MiniProgram
import com.radio.app.database.RadioDatabaseHelper

/**
 * v3.2.128: 完整小节目重复自动检查与清理。
 *
 * 判定口径（用户要求：同一个小节目可以在不同节目、不同时间段反复播出）：
 * 1. 只看指纹，不看栏目、不看 episode、不看播出日期——跨全部完整小节目两两比指纹相似度。
 * 2. 相似度用现有 chromaprint raw 比对口径（ChromaprintExtractor.compareFingerprintArraysFast，
 *    与第一层指纹快筛同一套 raw + 长度惩罚公式）；同一个内容只保留一条金指纹。
 * 3. 两类分开处理：
 *    - 真重复（同一次播出、同 episode、区间重叠）→ 多余软删 deleted=1，保留一条，
 *      日志 event=dedup type=instance_dup；
 *    - 播出实例（同一内容出现在不同节目/不同时段/不同日期）→ 一条都不删，
 *      只写同一个内容组 dedup_group（模板学习样本），日志 event=dedup type=instance_group。
 * 4. 指纹层合并：同一内容多条金指纹只留一条，其余 audio_fingerprints.deleted=1，
 *    相关小节目记录全部改指保留那条 fingerprint_id，日志 event=dedup type=fingerprint_merge。
 *
 * 代价控制：按时长排序后滑窗比对（时长比 < DURATION_RATIO_MIN 直接跳过，同内容端点只差毫秒，
 * 超过 15% 已不是同一份内容的容差范围），再加单次比对对数硬上限；
 * 全部运算在调用方后台线程执行，不阻塞界面、不在启动时运行。
 */
object MiniProgramDedup {

    /**
     * 判"同一内容"的相似度下限。
     * 依据：项目里 0.70 是"是否命中"的召回口径（宁可多召，用于水货匹配/试听比对）；
     * 本功能会真的软删记录、合并金指纹，必须严于召回口径。
     * 同一段 PCM 用毫秒级不同起止提指纹，raw 相似度通常 ≥0.95；取 0.92 留 3 个百分点余量。
     */
    const val SIMILARITY_MIN = 0.92f

    /**
     * 参与比对/合并的时长比下限（短/长）。
     * 依据：完整小节目都是从本地 PCM 按用户起止截取，同一内容重复标注只会差毫秒级端点；
     * 时长差超过 15%（如多一段片头/片尾）已属于不同版本内容，既不该合并也不该判重。
     */
    const val DURATION_RATIO_MIN = 0.85f

    /**
     * 同一次播出内判"区间重叠"的比例下限（重叠长度 / 较短一段长度）。
     * 依据：同段内容被标两次，毫秒级差异下重叠比例接近 1；低于 80% 更可能是
     * "长小节目里套了一个短小节目"，不能当作重复删除。
     */
    const val INSTANCE_OVERLAP_MIN = 0.80f

    /** 单次运行最多做的 chromaprint 比对对数；超出即停并如实记账，避免后台线程长时间占用。 */
    private const val MAX_COMPARES = 30000

    data class Stats(
        val records: Int = 0,
        val withFingerprint: Int = 0,
        val comparedPairs: Int = 0,
        val skippedPairs: Int = 0,
        val elapsedMs: Long = 0,
        val instanceDuplicates: Int = 0,
        val groups: Int = 0,
        val broadcastInstances: Int = 0,
        val fingerprintsMerged: Int = 0,
        val repointedRecords: Int = 0,
        val errors: Int = 0
    ) {
        fun summaryCn(): String =
            "完整小节目 $records 条（带指纹可判 $withFingerprint 条），比对 $comparedPairs 对" +
                (if (skippedPairs > 0) "，超出上限跳过 $skippedPairs 对（下次再查）" else "") +
                "，用时 ${elapsedMs}ms；同次播出重复软删 $instanceDuplicates 条，" +
                "内容组 $groups 个（跨节目/跨日期播出实例 $broadcastInstances 条保留不删），" +
                "合并金指纹 $fingerprintsMerged 条，改关联小节目 $repointedRecords 条" +
                (if (errors > 0) "，失败 $errors 处" else "")
    }

    private class Item(
        val mp: MiniProgram,
        val fpId: Long,
        val fpText: String,
        val frames: IntArray
    ) {
        val dur: Long get() = (mp.endMs ?: mp.startMs) - mp.startMs
    }

    fun run(context: Context, source: String): Stats {
        val started = System.currentTimeMillis()
        val db = RadioDatabaseHelper.getInstance(context)
        val all = try { db.getCompleteMiniPrograms() } catch (e: Exception) { emptyList() }
        if (all.size < 2) {
            return Stats(records = all.size, elapsedMs = System.currentTimeMillis() - started)
        }

        // 1) 取每条完整小节目的比对素材：优先关联指纹 id，其次按同节目同区间容差 200ms 反查金指纹
        val items = ArrayList<Item>(all.size)
        var errors = 0
        for (mp in all) {
            val fp = try { resolveFingerprint(db, mp) } catch (e: Exception) { null } ?: continue
            val frames = try { ChromaprintExtractor.parseFingerprint(fp.fingerprint).toIntArray() } catch (e: Exception) { IntArray(0) }
            if (frames.isEmpty()) continue
            items += Item(mp, fp.id, fp.fingerprint, frames)
        }
        val withFp = items.size

        // 2) 按时长排序后滑窗比对：时长比跌破下限即可跳出内层循环，不漏对也不做无意义比对
        val sorted = items.sortedBy { it.dur }
        val parent = IntArray(sorted.size) { it }
        fun find(x: Int): Int {
            var i = x
            while (parent[i] != i) {
                parent[i] = parent[parent[i]]
                i = parent[i]
            }
            return i
        }
        var compared = 0
        var skipped = 0
        val hits = ArrayList<FloatArray>()   // [i, j, similarity]
        for (i in sorted.indices) {
            for (j in i + 1 until sorted.size) {
                val longDur = sorted[j].dur.toFloat()
                if (longDur <= 0f) continue
                if (sorted[i].dur.toFloat() / longDur < DURATION_RATIO_MIN) break
                if (compared >= MAX_COMPARES) { skipped++; continue }
                compared++
                val sim = try {
                    ChromaprintExtractor.compareFingerprintArraysFast(sorted[i].frames, sorted[j].frames)
                } catch (e: Exception) {
                    errors++
                    continue
                }
                if (sim >= SIMILARITY_MIN) {
                    hits += floatArrayOf(i.toFloat(), j.toFloat(), sim)
                    val ra = find(i); val rb = find(j)
                    if (ra != rb) parent[ra] = rb
                }
            }
        }

        // 3) 连通组：相似度 ≥ 阈值视为同一内容
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        for (i in sorted.indices) groups.getOrPut(find(i)) { mutableListOf() }.add(i)
        // 组内两两相似度缓存（用于日志里的相似度，不再重复比对）
        val simCache = HashMap<Long, Float>()
        for (h in hits) {
            val i = h[0].toInt(); val j = h[1].toInt()
            simCache[pairKey(sorted[i].mp.id, sorted[j].mp.id)] = h[2]
        }

        var instanceDeleted = 0
        var groupCount = 0
        var broadcastInstances = 0
        var fpMerged = 0
        var repointed = 0
        for ((_, idxs) in groups) {
            if (idxs.size < 2) continue
            groupCount++
            // 保留条：信息最全优先，其次最早，最后 id 最小
            val members = idxs.map { sorted[it] }.sortedWith(
                compareByDescending<Item> { completeness(it.mp) }
                    .thenBy { it.mp.createdAt }
                    .thenBy { it.mp.id }
            )
            val keeper = members.first()
            val keeperFp = members.firstOrNull { it.fpId > 0 }?.fpId ?: 0L
            val groupId = groupIdOf(keeper.fpText, keeper.mp.id)

            // 3.1 同一次播出内的真重复：同 episode + 区间重叠 ≥ 阈值 → 多余软删
            val keptPerEpisode = HashMap<String, MutableList<Item>>()
            var groupDeleted = 0
            for (m in members) {
                val kept = keptPerEpisode[m.mp.episodeId]?.firstOrNull {
                    overlapRatio(it.mp, m.mp) >= INSTANCE_OVERLAP_MIN
                }
                if (kept != null) {
                    val ok = db.softDeleteMiniProgramAsDuplicate(m.mp.id, groupId, kept.mp.id)
                    if (ok) { instanceDeleted++; groupDeleted++ } else errors++
                    val sim = simCache[pairKey(kept.mp.id, m.mp.id)]
                        ?: ChromaprintExtractor.compareFingerprintArraysFast(kept.frames, m.frames)
                    MiniProgramLog.log(
                        context, "dedup", m.mp.episodeId, m.mp.name,
                        "keep=${kept.mp.startMs}-${kept.mp.endMs} del=${m.mp.startMs}-${m.mp.endMs}", source,
                        "type=instance_dup keepId=${kept.mp.id} delId=${m.mp.id} " +
                            "sim=${fmt(sim)} overlap=${fmt(overlapRatio(kept.mp, m.mp))} " +
                            "依据=同episode+区间重叠>=${INSTANCE_OVERLAP_MIN}+指纹相似>=${SIMILARITY_MIN} group=$groupId"
                    )
                } else {
                    keptPerEpisode.getOrPut(m.mp.episodeId) { mutableListOf() }.add(m)
                    // 3.2 播出实例：一条不删，写内容组；同内容共用同一条金指纹
                    if (keeperFp > 0) {
                        db.setMiniProgramFingerprintId(m.mp.id, keeperFp)
                    }
                    db.setMiniProgramDedup(m.mp.id, groupId, 0)
                    broadcastInstances++
                }
            }

            // 3.3 指纹层：同一内容只留一条金指纹，其余软删并把小节目改指保留指纹
            if (keeperFp > 0) {
                val keepFrames = members.first { it.fpId == keeperFp }.frames
                val mergedFps = LinkedHashSet<Long>()
                for (m in members) {
                    if (m.fpId <= 0 || m.fpId == keeperFp) continue
                    if (!mergedFps.add(m.fpId)) continue
                    val affected = db.repointMiniProgramFingerprint(m.fpId, keeperFp)
                    repointed += affected
                    val okFp = db.softDeleteAudioFingerprint(m.fpId)
                    if (okFp) fpMerged++ else errors++
                    val sim = try { ChromaprintExtractor.compareFingerprintArraysFast(keepFrames, m.frames) } catch (e: Exception) { 0f }
                    MiniProgramLog.log(
                        context, "dedup", m.mp.episodeId, m.mp.name,
                        "${m.mp.startMs}-${m.mp.endMs}", source,
                        "type=fingerprint_merge keepFp=$keeperFp mergedFp=${m.fpId} sim=${fmt(sim)} " +
                            "关联小节目=$affected 依据=指纹相似>=${SIMILARITY_MIN} group=$groupId"
                    )
                }
            }

            MiniProgramLog.log(
                context, "dedup", keeper.mp.episodeId, keeper.mp.name,
                "${keeper.mp.startMs}-${keeper.mp.endMs}", source,
                "type=instance_group group=$groupId 组内=${members.size} 保留条=${keeper.mp.id} " +
                    "播出实例(跨节目/跨日期不删)=${members.size - groupDeleted} 组内重复软删=$groupDeleted " +
                    "依据=指纹相似>=${SIMILARITY_MIN}"
            )
        }

        val stats = Stats(
            records = all.size,
            withFingerprint = withFp,
            comparedPairs = compared,
            skippedPairs = skipped,
            elapsedMs = System.currentTimeMillis() - started,
            instanceDuplicates = instanceDeleted,
            groups = groupCount,
            broadcastInstances = broadcastInstances,
            fingerprintsMerged = fpMerged,
            repointedRecords = repointed,
            errors = errors
        )
        MiniProgramLog.log(context, "dedup", "-", "-", "-", source, "type=summary ${stats.summaryCn()}")
        return stats
    }

    // ===== 内部工具 =====

    private fun resolveFingerprint(db: RadioDatabaseHelper, mp: MiniProgram): com.radio.app.database.AudioFingerprint? {
        val byId = db.getAudioFingerprintById(mp.fingerprintId)
        if (byId != null && byId.fingerprint.isNotBlank()) return byId
        val end = mp.endMs ?: return null
        return db.findAudioFingerprintByRange(mp.episodeId, mp.startMs, end)
    }

    /** 信息完整度：名称/栏目标识/播出日期/关联指纹/声学特征/档位，用于挑保留条 */
    private fun completeness(p: MiniProgram): Int =
        (if (p.name.isNotBlank()) 4 else 0) +
            (if (p.programKey.isNotBlank()) 2 else 0) +
            (if (!p.episodeDate.isNullOrBlank()) 2 else 0) +
            (if (p.fingerprintId > 0) 2 else 0) +
            (if (p.featJson.isNotBlank()) 1 else 0) +
            (if (p.slot.isNotBlank()) 1 else 0)

    /** 重叠长度占较短一段的比例 */
    private fun overlapRatio(a: MiniProgram, b: MiniProgram): Float {
        val aS = a.startMs; val aE = a.endMs ?: a.startMs
        val bS = b.startMs; val bE = b.endMs ?: b.startMs
        val overlap = minOf(aE, bE) - maxOf(aS, bS)
        if (overlap <= 0) return 0f
        val shorter = minOf(aE - aS, bE - bS).coerceAtLeast(1)
        return overlap.toFloat() / shorter.toFloat()
    }

    private fun pairKey(a: Long, b: Long): Long =
        if (a < b) a * 1_000_003L + b else b * 1_000_003L + a

    /** 内容组标识：取保留条指纹文本的 FNV-1a 32 位摘要；无指纹时退回保留条 id，保证稳定可读 */
    private fun groupIdOf(fpText: String, fallbackId: Long): String {
        if (fpText.isBlank()) return "mg-m$fallbackId"
        var h = -0x340d631b7bdddcdbL
        for (ch in fpText) {
            h = h xor ch.code.toLong()
            h *= 1099511628211L
        }
        val hex = java.lang.Long.toHexString(h and 0xFFFFFFFFL)
        return "mg-" + hex.padStart(8, '0')
    }

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)
}
