package com.pixelrelay.sender

import kotlinx.coroutines.sync.withLock

import com.pixelrelay.core.MetaStore

/**
 * 자동 보내기가 꺼져 있을 때 사용자가 직접 "보내라"고 한 항목(지금 보내기·선택한 사진 보내기)의 sha 집합.
 * 엔진은 자동 보내기가 꺼져 있으면 이 집합에 든 항목만 보내고(재시도 포함), 끝난 항목은 실행 때마다 집합에서 뺀다.
 */
class ManualSendSet(private val meta: MetaStore) {
    companion object {
        const val KEY = "manualSendShas"
        /** 읽기-수정-쓰기를 직렬화한다(add·prune 가 서로의 결과를 덮어쓰지 않게) */
        private val LOCK = kotlinx.coroutines.sync.Mutex()
    }

    suspend fun all(): Set<String> = (meta.getString(KEY) ?: "").split('\n').filter { it.isNotEmpty() }.toSet()

    suspend fun add(shas: Collection<String>) {
        if (shas.isEmpty()) return
        LOCK.withLock { meta.putString(KEY, (all() + shas).joinToString("\n")) }
    }

    /** 아직 안 끝난 항목(unfinished)만 남긴다. */
    suspend fun prune(unfinished: Set<String>) = LOCK.withLock {
        val cur = all()
        val keep = cur.filter { it in unfinished }
        if (keep.size != cur.size) meta.putString(KEY, keep.joinToString("\n"))
    }
}
