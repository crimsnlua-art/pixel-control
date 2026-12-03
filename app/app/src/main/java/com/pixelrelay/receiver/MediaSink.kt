package com.pixelrelay.receiver

import com.pixelrelay.core.Hashing
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream

/** deleteOwn 결과: DELETED = 지움, GONE = 원본·격리 파일이 이미 없음(복구용), REFUSED = 아무것도 지우지 않음, PENDING = 격리 파일을 되돌리지 못해 다음 복구가 이어받아야 함 */
enum class DeleteOutcome { DELETED, GONE, REFUSED, PENDING }

sealed class CommitResult {
    data class Ok(val path: String, val mediaId: Long?) : CommitResult()
    object HashMismatch : CommitResult()
    object Missing : CommitResult()
}

/**
 * 픽셀 저장 경계(설계서 2·6절): begin / append / commit / exists.
 * 실제 구현 = [FileMediaSink] (legacy 방식), 테스트에서는 같은 클래스를 임시 폴더에 쓰거나 가짜를 쓴다.
 */
interface MediaSink {
    fun freeBytes(): Long
    fun totalBytes(): Long

    /** 받다 만 부분 파일 길이. 없으면 0. */
    fun partialLength(sha: String): Long

    /** 부분 파일을 준비하고(없으면 만들고) 현재 길이를 돌려준다. */
    fun begin(sha: String): Long

    /** 부분 파일 끝에 이어 쓰는 출력 스트림. */
    fun openAppend(sha: String): OutputStream

    fun discard(sha: String)

    /** 전체 SHA-256 을 확인하고 공개한다. 불일치면 부분 파일을 지우고 HashMismatch. */
    fun commit(sha: String, name: String, takenAt: Long, mime: String): CommitResult

    /** 실제 파일 경로에 파일이 있는가 */
    fun exists(path: String): Boolean

    /** 이 경로 파일의 MediaStore id. 등록 안 됐으면 null. */
    fun mediaStoreId(path: String): Long?

    /** 이 id 가 MediaStore 에 있는가 */
    fun mediaStoreHas(id: Long): Boolean

    /**
     * 우리가 만든 파일만 지운다. 대상을 같은 폴더의 숨은 격리 이름(.trash/{sha})으로 먼저 옮긴 뒤(원자적 이름 바꾸기),
     * 격리된 파일의 SHA-256 이 [sha] 와 같을 때만 그 격리 파일을 지우고 원래 경로를 다시 스캔한다([mediaId] 로 MediaStore 행을 지우지는 않는다).
     * 해시가 다르면 원래 이름으로 되돌린다. 경로가 저장 폴더 바로 아래가 아니면 아무것도 하지 않는다.
     * 재시작 복구를 위해 격리 중인 파일이 이미 있으면 그것을 이어서 처리하고, 원본·격리 모두 없으면 GONE.
     */
    fun deleteOwn(path: String, sha: String, mediaId: Long? = null): DeleteOutcome = DeleteOutcome.REFUSED
}

/** MediaStore 연동 경계. 안드로이드 실제 구현은 MediaScannerConnection / ContentResolver 를 쓴다. */
interface MediaIndex {
    /** 파일을 MediaStore 에 알리고(scanFile) id 를 돌려준다. 실패하면 null. */
    fun scan(path: String, mime: String): Long?
    fun idForPath(path: String): Long?
    fun hasId(id: Long): Boolean

    /** 이 경로를 다시 스캔한다(파일이 없으면 스캐너가 MediaStore 행을 정리). 행을 직접 delete 하지 않는다. */
    fun rescan(path: String) {}
}

object NoIndex : MediaIndex {
    override fun scan(path: String, mime: String): Long? = null
    override fun idForPath(path: String): Long? = null
    override fun hasId(id: Long): Boolean = false
}

/**
 * 파일 시스템 위의 저장(설계서 6절): `.partial/{sha}.part` 에 직접 append, commit 에서 해시 확인 후
 * 같은 볼륨 안 rename 으로 `{root}/{원래 이름}` 공개 -> setLastModified(takenAt) -> scanFile.
 */
class FileMediaSink(
    private val root: File,
    private val free: () -> Long = { root.usableSpace },
    private val total: () -> Long = { root.totalSpace },
    private val index: MediaIndex = NoIndex,
) : MediaSink {
    private val partialDir = File(root, ".partial")

    companion object {
        private val SHA = Regex("^[0-9a-f]{64}$")

        /** 공개(rename) 단계는 전역 잠금으로 직렬화한다. */
        private val PUBLISH_LOCK = Any()
    }

    /** 입력 검증: sha 는 64자리 소문자 hex 만, 경로는 .partial 안으로 정규화되는지 검사. */
    private fun partial(sha: String): File {
        require(SHA.matches(sha)) { "sha 형식 오류" }
        val f = File(partialDir, "$sha.part")
        check(f.canonicalFile.parentFile == partialDir.canonicalFile) { "저장 경로가 .partial 밖" }
        return f
    }

    private fun ensureDirs() {
        partialDir.mkdirs()
        val nomedia = File(partialDir, ".nomedia")
        if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
    }

    override fun freeBytes(): Long = free()
    override fun totalBytes(): Long = total()

    override fun partialLength(sha: String): Long = partial(sha).takeIf { it.exists() }?.length() ?: 0L

    override fun begin(sha: String): Long {
        ensureDirs()
        val f = partial(sha)
        if (!f.exists()) f.createNewFile()
        return f.length()
    }

    override fun openAppend(sha: String): OutputStream {
        ensureDirs()
        return java.io.FileOutputStream(partial(sha), true).buffered(64 * 1024)
    }

    override fun discard(sha: String) {
        partial(sha).delete()
    }

    private fun safeName(name: String): String {
        val n = name.replace('\\', '/').substringAfterLast('/').trim().ifEmpty { "file" }
        return n.filter { it != '\u0000' }
    }

    /** 공개 이름 후보: 원래 이름 -> 이름_sha8 -> 이름_sha8_2 -> 이름_sha8_3 ... */
    private fun candidateName(name: String, sha: String, idx: Int): String {
        val n = safeName(name)
        if (idx == 0) return n
        val dot = n.lastIndexOf('.')
        val base = if (dot > 0) n.substring(0, dot) else n
        val ext = if (dot > 0) n.substring(dot) else ""
        return if (idx == 1) "${base}_${sha.take(8)}$ext" else "${base}_${sha.take(8)}_$idx$ext"
    }

    override fun commit(sha: String, name: String, takenAt: Long, mime: String): CommitResult {
        val p = partial(sha)
        if (!p.exists()) return CommitResult.Missing
        val actual = FileInputStream(p).use { Hashing.sha256Hex(it) }
        if (actual != sha) {
            p.delete()
            return CommitResult.HashMismatch
        }
        root.mkdirs()
        var published: File? = null
        synchronized(PUBLISH_LOCK) {
            for (idx in 0..10_000) {
                val t = File(root, candidateName(name, sha, idx))
                if (t.exists()) continue
                try {
                    // 옵션 없는 move: 대상이 있으면 덮어쓰지 않고 예외(기존 파일 교체 금지). 같은 볼륨 rename.
                    java.nio.file.Files.move(p.toPath(), t.toPath())
                    published = t
                    break
                } catch (e: java.nio.file.FileAlreadyExistsException) {
                    continue
                } catch (e: java.io.IOException) {
                    return CommitResult.Missing
                }
            }
        }
        val target = published ?: return CommitResult.Missing
        if (takenAt > 0) target.setLastModified(takenAt)
        val id = index.scan(target.absolutePath, mime)
        return CommitResult.Ok(target.absolutePath, id)
    }

    private val trashDir = File(root, ".trash")

    /** 시험용: 격리한 직후(해시 확인 전)에 불리는 훅 */
    @Volatile internal var afterQuarantine: (() -> Unit)? = null

    override fun deleteOwn(path: String, sha: String, mediaId: Long?): DeleteOutcome {
        if (!SHA.matches(sha)) return DeleteOutcome.REFUSED
        return try {
            val orig = File(path)
            val rootDir = root.canonicalFile
            val parent = orig.absoluteFile.parentFile?.canonicalFile
            if (parent != rootDir || orig.name.startsWith(".")) return DeleteOutcome.REFUSED
            trashDir.mkdirs()
            val nomedia = File(trashDir, ".nomedia")
            if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
            val t = File(trashDir, sha)
            if (!t.exists()) {
                if (!orig.exists()) return DeleteOutcome.GONE
                if (!orig.isFile) return DeleteOutcome.REFUSED
                // 이름 바꾸기가 원자적이라 이 순간 이후 원래 경로의 새 파일은 우리 대상이 아니다
                try { java.nio.file.Files.move(orig.toPath(), t.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE) } catch (e: Exception) { return DeleteOutcome.REFUSED }
            }
            // 격리 뒤에는 어떤 예외·불일치가 나도 원래 이름으로 되돌린다. 되돌리지 못하면 PENDING(장부는 삭제 진행 중으로 남아 복구가 이어받는다)
            val ok = try {
                afterQuarantine?.invoke()
                t.isFile && FileInputStream(t).use { Hashing.sha256Hex(it) } == sha
            } catch (e: Exception) { return settleBack(t, orig, sha) }
            if (!ok) { restore(t, orig, sha); return if (t.exists()) DeleteOutcome.PENDING else DeleteOutcome.REFUSED }
            // 실제 파일은 검증한 격리 파일만 지운다. MediaStore 행은 ContentResolver.delete 로 지우지 않고(Android 10 에서는 연결된 실제 파일까지 지움)
            // 원래 경로를 다시 스캔해 스캐너가 정리하게 한다. 격리 폴더는 숨김 + .nomedia 라 MediaStore 에 잡히지 않는다.
            if (!t.delete()) return settleBack(t, orig, sha)
            runCatching { index.rescan(orig.absolutePath) }
            DeleteOutcome.DELETED
        } catch (e: Exception) { DeleteOutcome.REFUSED }
    }

    private fun settleBack(t: File, orig: File, sha: String): DeleteOutcome {
        restore(t, orig, sha)
        return if (t.exists()) DeleteOutcome.PENDING else DeleteOutcome.REFUSED
    }

    /** 격리 파일을 원래 이름으로 되돌린다. 그 이름이 이미 쓰이면 이름_sha8_restored 로 둔다(사용자 파일을 잃지 않는다). */
    private fun restore(t: File, orig: File, sha: String) {
        if (!t.exists()) return
        // 옵션 없는 move: 대상이 있으면 덮어쓰지 않고 예외
        if (!orig.exists()) try { java.nio.file.Files.move(t.toPath(), orig.toPath()); return } catch (e: Exception) { }
        val alt = File(orig.parentFile, "${orig.nameWithoutExtension}_${sha.take(8)}_restored${if (orig.extension.isEmpty()) "" else "." + orig.extension}")
        runCatching { java.nio.file.Files.move(t.toPath(), alt.toPath()) }
    }

    override fun exists(path: String): Boolean = File(path).exists()
    override fun mediaStoreId(path: String): Long? = index.idForPath(path)
    override fun mediaStoreHas(id: Long): Boolean = index.hasId(id)
}
